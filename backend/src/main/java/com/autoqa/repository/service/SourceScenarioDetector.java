package com.autoqa.repository.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conservative smoke checks: do not invent fixture IDs, request bodies, mount points or page copy. */
final class SourceScenarioDetector {
    private static final Set<String> SKIP = Set.of("node_modules", ".git", "dist", "build", "target", ".next",
            "coverage", "__tests__", "tests", "test", "fixtures", "examples", "docs", "stories", "__mocks__", "e2e", "cypress");
    private static final String PATH = "(/[\\w./~-]*)";
    private static final Pattern IMPORT = Pattern.compile("(?m)^\\s*(?:import\\s+(\\w+)\\s+from\\s+['\"](\\.[^'\"]+)['\"]"
            + "|(?:const|let|var)\\s+(\\w+)\\s*=\\s*require\\(\\s*['\"](\\.[^'\"]+)['\"]\\s*\\))");
    private static final Pattern MOUNT = Pattern.compile("(?m)^\\s*app\\.use\\(\\s*['\"]" + PATH + "['\"]\\s*,\\s*(\\w+)\\s*\\)");
    private static final Pattern GET = Pattern.compile("(?m)^\\s*(app|router)\\.get\\(\\s*['\"]" + PATH
            + "['\"]\\s*,\\s*(?=(?:async\\s+)?(?:\\(|function\\b)|\\w+\\s*\\))");
    private static final Pattern ARROW_HANDLER = Pattern.compile("(?:async\\s+)?\\(\\s*\\w+\\s*,\\s*(\\w+)\\s*\\)\\s*=>");
    private static final Pattern ROUTES = Pattern.compile("<Routes\\s*>(.*?)</Routes>", Pattern.DOTALL);
    // Only unconditional, direct children. Nested layouts and role/fixture-dependent branches need a spec.
    private static final Pattern ROUTE = Pattern.compile("\\s*<Route\\s+(?:exact\\s+)?(?:path=['\"]([^'\"]+)['\"]|index)\\s+"
            + "element=\\{\\s*<(\\w+)\\s*/>\\s*}\\s*/>");
    private static final Pattern STANDALONE_COMMENT = Pattern.compile("(?ms)^\\h*/\\*.*?\\*/|\\{/\\*.*?\\*/\\s*}");
    private static final Pattern MARKER = Pattern.compile("<(h[1-3]|label)\\b[^>]*>\\s*(?:<[A-Z]\\w*\\b[^>]*/>\\s*)*(?!\\s*</)([^\\s<>{}\"][^<>{}\"]{0,99}?)\\s*</\\1>");
    private static final Pattern ENTITY = Pattern.compile("&(?:#\\d+|#x[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]+);");
    private static final Pattern TITLE = Pattern.compile("(?i)<title>\\s*([^<>{}&%]+?)\\s*</title>");
    private static final Pattern RETURN = Pattern.compile("(?:\\breturn|=>)\\s*\\(?\\s*<");
    private static final Pattern EXPORT_DEFAULT_FN = Pattern.compile("(?m)^\\s*export\\s+default\\s+(?:async\\s+)?function\\b");
    private static final Pattern NEXT_PAGE_FILE = Pattern.compile("^page\\.(?:jsx?|tsx?)$");
    private static final Pattern NEXT_LAYOUT_FILE = Pattern.compile("^layout\\.(?:jsx?|tsx?)$");
    private static final Pattern NEXT_METADATA_TITLE = Pattern.compile("(?s)\\bmetadata\\b.*?\\btitle\\s*:\\s*[\"']([^\"'{}\\r\\n]{1,120})[\"']");
    private static final Pattern SPRING_REST_CONTROLLER = Pattern.compile("@RestController\\b");
    private static final Pattern SPRING_CLASS_DECL = Pattern.compile("\\bclass\\s+\\w+");
    private static final Pattern SPRING_REQUEST_MAPPING = Pattern.compile("@RequestMapping\\s*\\(");
    private static final Pattern SPRING_GET_MAPPING = Pattern.compile("@(?:GetMapping|RequestMapping)\\b");
    private static final Pattern SPRING_PATH_ARG = Pattern.compile("^\\s*\"([^\"]*)\"|\\b(?:value|path)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern SPRING_REQUEST_PARAM = Pattern.compile("@RequestParam(?:\\s*\\(([^)]*)\\))?");
    private static final Pattern SECURITY_ANNOTATION = Pattern.compile("@(?:PreAuthorize|Secured|RolesAllowed)\\b");

    String generate(Path root, String projectName) throws IOException {
        Set<Path> sources = new LinkedHashSet<>();
        List<Path> javaSources = new ArrayList<>();
        Map<String, String> pages = new TreeMap<>();
        boolean hasMainBackend = Files.isDirectory(root.resolve("backend"))
                || Files.isDirectory(root.resolve("server"))
                || Files.isDirectory(root.resolve("api"));

        try (var walk = RepositoryAnalyzer.walkSkipping(root, 12, SKIP)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                Path rel = root.relativize(file);
                if (hasMainBackend && rel.getNameCount() > 1) {
                    String top = rel.getName(0).toString().toLowerCase();
                    if (top.startsWith("demo-") || top.startsWith("sample-") || top.startsWith("demo_") || top.startsWith("sample_")) {
                        continue;
                    }
                }
                String name = file.getFileName().toString();
                if (name.matches(".*\\.(?:jsx?|tsx?)") && !name.matches(".*\\.(?:test|spec|stories|min)\\..*")) {
                    sources.add(file.normalize());
                } else if (name.endsWith(".java") && !name.matches(".*Tests?\\.java$")) {
                    javaSources.add(file.normalize());
                } else if (name.equals("index.html")) {
                    Path dir = file.getParent();
                    if (dir.getFileName().toString().equals("public")) dir = dir.getParent();
                    if (!dir.equals(root) && !Files.isRegularFile(dir.resolve("package.json"))) continue;
                    String html = Files.readString(file);
                    Matcher marker = MARKER.matcher(html);
                    Matcher title = TITLE.matcher(html);
                    if (marker.find() && !ENTITY.matcher(marker.group(2)).find()) {
                        addPage(pages, "/", markerCheck(marker), rel);
                    } else if (title.find()) {
                        addPage(pages, "/", "page title: " + text(title.group(1)), rel);
                    }
                }
            }
        }

        Map<Path, Set<String>> mounts = new HashMap<>();
        record Handler(Path file, String receiver, String path, boolean json) {}
        List<Handler> handlers = new ArrayList<>();
        for (Path file : sources) {
            String rawCode = Files.readString(file);
            String code = STANDALONE_COMMENT.matcher(rawCode).replaceAll("");
            Matcher get = GET.matcher(code);
            while (get.find()) handlers.add(new Handler(file, get.group(1), get.group(2), declaresJson(code, get.end())));

            detectNextRoute(file, rawCode, root, pages);

            if (!code.contains("app.use") && !code.contains("<Routes")) continue;
            Map<String, Path> imports = localImports(file, code, sources);
            Matcher mount = MOUNT.matcher(code);
            while (mount.find()) {
                Path router = imports.get(mount.group(2));
                if (router != null) mounts.computeIfAbsent(router, k -> new TreeSet<>()).add(mount.group(1));
            }
            Matcher routes = ROUTES.matcher(code);
            while (routes.find()) {
                Matcher route = ROUTE.matcher(routes.group(1));
                while (route.lookingAt()) {
                    String path = route.group(1);
                    Path component = imports.get(route.group(2));
                    if (path != null && path.matches(PATH) && component != null) {
                        extractUnconditionalMarker(Files.readString(component))
                                .ifPresent(check -> addPage(pages, path, check, root.relativize(component)));
                    }
                    route.region(route.end(), route.regionEnd());
                }
            }
        }

        Map<String, String> endpoints = new TreeMap<>();
        for (Handler handler : handlers) {
            Set<String> prefixes = handler.receiver().equals("app") ? Set.of("") : mounts.getOrDefault(handler.file(), Set.of());
            for (String prefix : prefixes) {
                String path = (prefix + handler.path()).replaceAll("/{2,}", "/");
                endpoints.putIfAbsent(path, "## Scenario: GET " + path + (handler.json() ? " returns JSON" : " returns HTTP 2xx") + "\n- Source: "
                        + root.relativize(handler.file()) + "\n- Send GET " + path + "\n- Expected: HTTP 2xx\n"
                        + (handler.json() ? "- Expected: JSON response\n" : "") + "\n");
            }
        }
        for (Path javaFile : javaSources) {
            detectSpringEndpoints(javaFile, root, endpoints);
        }
        StringBuilder spec = new StringBuilder();
        if (!endpoints.isEmpty()) spec.append("# Feature: ").append(projectName).append(" Endpoints\n\n").append(String.join("", endpoints.values()));
        if (!pages.isEmpty()) spec.append("# Feature: ").append(projectName).append(" Views\n\n").append(String.join("", pages.values()));
        return spec.toString();
    }

    private static boolean declaresJson(String code, int start) {
        Matcher params = ARROW_HANDLER.matcher(code).region(start, code.length());
        if (!params.lookingAt()) return false;
        // Inspect this callback only, never a later handler's response. Mask string literals.
        StringBuilder body = new StringBuilder();
        int depth = 1;
        char quote = 0;
        for (int i = params.end(); i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'' || c == '`') {
                quote = c;
                body.append(' ');
            } else if (c == '/') {
                return false; // Comments, regexes and other complex expressions: infer status only.
            } else {
                if (c == '(') depth++;
                if (c == ')' && --depth == 0) {
                    String receiver = "\\b" + Pattern.quote(params.group(1)) + "\\s*\\.\\s*";
                    return Pattern.compile(receiver + "(?:status\\(2\\d\\d\\)\\.)?json\\s*\\(").matcher(body).find()
                            && !Pattern.compile("\\.(?:send\\w*|render|redirect|end|format|download)\\s*\\(").matcher(body).find();
                }
                body.append(c);
            }
        }
        return false;
    }

    private static Map<String, Path> localImports(Path file, String code, Set<Path> files) {
        Map<String, Path> imports = new HashMap<>();
        Matcher m = IMPORT.matcher(code);
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(3);
            String module = m.group(2) != null ? m.group(2) : m.group(4);
            for (String suffix : List.of("", ".js", ".jsx", ".ts", ".tsx", "/index.js", "/index.tsx")) {
                Path candidate = file.getParent().resolve(module + suffix).normalize();
                if (files.contains(candidate)) {
                    imports.put(name, candidate);
                    break;
                }
            }
        }
        return imports;
    }

    private static Optional<String> extractUnconditionalMarker(String view) {
        Matcher exportFn = EXPORT_DEFAULT_FN.matcher(view);
        int searchFrom = exportFn.find() ? exportFn.start() : 0;
        boolean scopedToExportFn = searchFrom > 0;

        Matcher render = RETURN.matcher(view);
        int pos = searchFrom;
        while (render.find(pos)) {
            if (scopedToExportFn) {
                int fnDepth = braceDepthBetween(view, searchFrom, render.start());
                if (fnDepth != 1) {
                    pos = render.end();
                    continue;
                }
            } else {
                int stmtStart = Math.max(view.lastIndexOf(';', render.start()), Math.max(view.lastIndexOf('{', render.start()), view.lastIndexOf('}', render.start())));
                String prefix = view.substring(Math.max(0, stmtStart + 1), render.start());
                if (prefix.matches("(?s).*\\bif\\s*\\(.*")) {
                    pos = render.end();
                    continue;
                }
            }
            Optional<String> found = scanJsxForMarker(view, render.end() - 1);
            if (found.isPresent()) return found;
            pos = render.end();
        }
        return Optional.empty();
    }

    private static int braceDepthBetween(String code, int start, int end) {
        int depth = 0;
        char quote = 0;
        for (int i = start; i < end; i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '/' && i + 1 < end && code.charAt(i + 1) == '/') {
                int nl = code.indexOf('\n', i + 2);
                i = nl < 0 ? end : nl;
            } else if (c == '/' && i + 1 < end && code.charAt(i + 1) == '*') {
                int close = code.indexOf("*/", i + 2);
                i = close < 0 ? end : close + 1;
            } else if (c == '"' || c == '\'' || c == '`') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return depth;
    }

    private static Optional<String> scanJsxForMarker(String view, int jsxStart) {
        int jsxBraceDepth = 0;
        boolean inTag = false;
        char quote = 0;
        for (int i = jsxStart; i < view.length(); i++) {
            char c = view.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
                continue;
            }
            if (jsxBraceDepth > 0) {
                if (c == '/' && i + 1 < view.length() && view.charAt(i + 1) == '/') {
                    int nl = view.indexOf('\n', i + 2);
                    i = nl < 0 ? view.length() : nl;
                } else if (c == '/' && i + 1 < view.length() && view.charAt(i + 1) == '*') {
                    int close = view.indexOf("*/", i + 2);
                    i = close < 0 ? view.length() : close + 1;
                } else if (c == '"' || c == '\'' || c == '`') {
                    quote = c;
                } else if (c == '{') {
                    jsxBraceDepth++;
                } else if (c == '}') {
                    jsxBraceDepth--;
                }
                continue;
            }
            if (inTag) {
                if (c == '"' || c == '\'') {
                    quote = c;
                } else if (c == '{') {
                    jsxBraceDepth++;
                } else if (c == '>') {
                    inTag = false;
                }
                continue;
            }
            if (c == '{') {
                jsxBraceDepth++;
            } else if (c == '}') {
                break; // Closed the enclosing component function body
            } else if (c == '<') {
                Matcher marker = MARKER.matcher(view).region(i, view.length());
                if (marker.lookingAt() && !ENTITY.matcher(marker.group(2)).find()) {
                    return Optional.of(markerCheck(marker));
                }
                inTag = true;
            }
        }
        return Optional.empty();
    }

    private static void detectNextRoute(Path file, String rawCode, Path root, Map<String, String> pages) {
        String filename = file.getFileName().toString();
        if (NEXT_PAGE_FILE.matcher(filename).matches()) {
            Path appDir = findNextRouterRoot(file.getParent(), root, "app");
            if (appDir == null) return;
            List<String> segments = new ArrayList<>();
            if (!file.getParent().equals(appDir)) {
                for (Path part : appDir.relativize(file.getParent())) {
                    String seg = part.toString();
                    if (seg.matches("\\([^)]+\\)")) continue; // Next.js route group
                    if (seg.startsWith("[") || seg.startsWith("@") || seg.startsWith("_") || seg.startsWith("(")) return;
                    segments.add(seg);
                }
            }
            String routePath = "/" + String.join("/", segments);
            Optional<String> check = extractUnconditionalMarker(rawCode);
            Path source = root.relativize(file);
            if (check.isEmpty() && "/".equals(routePath)) {
                for (String ext : List.of("tsx", "jsx", "ts", "js")) {
                    Path layout = file.getParent().resolve("layout." + ext);
                    if (Files.isRegularFile(layout)) {
                        try {
                            Matcher title = NEXT_METADATA_TITLE.matcher(Files.readString(layout));
                            if (title.find()) {
                                check = Optional.of("page title: " + text(title.group(1)));
                                source = root.relativize(layout);
                                break;
                            }
                        } catch (IOException ignored) {}
                    }
                }
            }
            Path finalSource = source;
            check.ifPresent(c -> addPage(pages, routePath, c, finalSource));
            return;
        }

        if (filename.matches(".*\\.(?:jsx?|tsx?)$")) {
            Path pagesDir = findNextRouterRoot(file.getParent(), root, "pages");
            if (pagesDir == null) return;
            Path rel = pagesDir.relativize(file);
            List<String> segments = new ArrayList<>();
            for (int i = 0; i < rel.getNameCount(); i++) {
                String seg = rel.getName(i).toString();
                if (i == rel.getNameCount() - 1) seg = seg.replaceFirst("\\.[^.]+$", "");
                if (i == 0 && "api".equals(seg)) return;
                if (seg.startsWith("[") || seg.startsWith("_") || "404".equals(seg) || "500".equals(seg)) return;
                if (i == rel.getNameCount() - 1 && "index".equals(seg)) continue;
                segments.add(seg);
            }
            String routePath = "/" + String.join("/", segments);
            extractUnconditionalMarker(rawCode).ifPresent(c -> addPage(pages, routePath, c, root.relativize(file)));
        }
    }

    private static Path findNextRouterRoot(Path startDir, Path root, String dirName) {
        Path normalizedRoot = root.normalize();
        for (Path cur = startDir; cur != null && cur.normalize().startsWith(normalizedRoot); cur = cur.getParent()) {
            if (cur.getFileName() != null && dirName.equals(cur.getFileName().toString())) {
                Path parent = cur.getParent();
                if (parent != null && parent.normalize().startsWith(normalizedRoot)) {
                    if (isNextServiceRoot(parent)) return cur;
                    if (parent.getFileName() != null && "src".equals(parent.getFileName().toString())) {
                        Path grandParent = parent.getParent();
                        if (grandParent != null && grandParent.normalize().startsWith(normalizedRoot) && isNextServiceRoot(grandParent)) {
                            return cur;
                        }
                    }
                }
            }
            if (cur.normalize().equals(normalizedRoot)) break;
        }
        return null;
    }

    private static boolean isNextServiceRoot(Path dir) {
        for (String cfg : List.of("next.config.ts", "next.config.js", "next.config.mjs", "next.config.cjs")) {
            if (Files.isRegularFile(dir.resolve(cfg))) return true;
        }
        Path pkg = dir.resolve("package.json");
        if (Files.isRegularFile(pkg)) {
            try {
                return Files.readString(pkg).contains("\"next\"");
            } catch (IOException ignored) {}
        }
        return false;
    }

    private static void detectSpringEndpoints(Path javaFile, Path root, Map<String, String> endpoints) throws IOException {
        String raw = Files.readString(javaFile);
        if (!raw.contains("@RestController")) return;
        String code = stripJavaComments(raw);
        if (!SPRING_REST_CONTROLLER.matcher(code).find()) return;

        Matcher classDecl = SPRING_CLASS_DECL.matcher(code);
        if (!classDecl.find()) return;
        String classHeader = code.substring(0, classDecl.start());
        if (SECURITY_ANNOTATION.matcher(classHeader).find()) return;

        String classPrefix = "";
        Matcher classMapping = SPRING_REQUEST_MAPPING.matcher(classHeader);
        if (classMapping.find()) {
            String args = balancedParens(classHeader, classMapping.end() - 1);
            if (args == null || args.contains("{")) return;
            Matcher p = SPRING_PATH_ARG.matcher(args);
            if (p.find()) classPrefix = p.group(1) != null ? p.group(1) : p.group(2);
        }

        Matcher mapping = SPRING_GET_MAPPING.matcher(code).region(classDecl.end(), code.length());
        while (mapping.find()) {
            int afterAnnotation = mapping.end();
            String args = "";
            int searchSigFrom = afterAnnotation;
            while (searchSigFrom < code.length() && Character.isWhitespace(code.charAt(searchSigFrom))) searchSigFrom++;
            if (searchSigFrom < code.length() && code.charAt(searchSigFrom) == '(') {
                args = balancedParens(code, searchSigFrom);
                if (args == null) continue;
                searchSigFrom += args.length() + 2;
            }
            if (mapping.group().equals("@RequestMapping") && !args.contains("RequestMethod.GET")) continue;
            if (args.contains("{")) continue;
            if (args.contains("produces") && !args.toLowerCase().contains("json")) continue;

            String methodPath = "";
            if (!args.isBlank()) {
                Matcher p = SPRING_PATH_ARG.matcher(args);
                if (p.find()) methodPath = p.group(1) != null ? p.group(1) : p.group(2);
            }

            int bodyBrace = code.indexOf('{', searchSigFrom);
            int semi = code.indexOf(';', searchSigFrom);
            if (bodyBrace < 0 || (semi >= 0 && semi < bodyBrace)) continue;
            String sig = code.substring(searchSigFrom, bodyBrace);
            if (SECURITY_ANNOTATION.matcher(sig).find()) continue;

            int parenOpen = sig.lastIndexOf('(');
            int parenClose = sig.lastIndexOf(')');
            if (parenOpen < 0 || parenClose < parenOpen) continue;
            String beforeParams = sig.substring(0, parenOpen).trim();
            String params = sig.substring(parenOpen + 1, parenClose);
            if (!springParamsAreOptional(params)) continue;

            String returnType = beforeParams.replaceFirst("\\s+\\w+$", "").trim();
            if (returnType.matches("(?s).*\\b(?:void|Void|StreamingResponseBody|Resource|ModelAndView)\\b.*") || returnType.contains("byte[]")) {
                continue;
            }
            boolean returnsJson = !returnType.matches("(?s)(?:.*\\s)?(?:String|(?:ResponseEntity|Mono|Flux|Optional)<\\s*String\\s*>)$")
                    && !args.toLowerCase().contains("text/");

            String fullPath = ("/" + classPrefix + "/" + methodPath).replaceAll("/{2,}", "/");
            if (fullPath.length() > 1 && fullPath.endsWith("/")) fullPath = fullPath.substring(0, fullPath.length() - 1);
            if (fullPath.contains("{") || fullPath.contains("}") || fullPath.contains("*")) continue;

            endpoints.putIfAbsent(fullPath, "## Scenario: GET " + fullPath + (returnsJson ? " returns JSON" : " returns HTTP 2xx")
                    + "\n- Source: " + root.relativize(javaFile)
                    + "\n- Send GET " + fullPath
                    + "\n- Expected: HTTP 2xx\n"
                    + (returnsJson ? "- Expected: JSON response\n" : "") + "\n");
        }
    }

    private static boolean springParamsAreOptional(String params) {
        if (params.contains("@PathVariable") || params.contains("@RequestBody") || params.contains("@RequestHeader")
                || params.contains("@AuthenticationPrincipal") || params.matches("(?s).*\\b(?:Principal|Authentication|HttpServletRequest)\\b.*")) {
            return false;
        }
        Matcher rp = SPRING_REQUEST_PARAM.matcher(params);
        while (rp.find()) {
            String args = rp.group(1);
            if (args == null) return false;
            boolean optional = args.matches("(?s).*\\brequired\\s*=\\s*false\\b.*") || args.matches("(?s).*\\bdefaultValue\\s*=.*");
            if (!optional) return false;
        }
        return true;
    }

    private static String balancedParens(String code, int openIdx) {
        if (openIdx < 0 || openIdx >= code.length() || code.charAt(openIdx) != '(') return null;
        int depth = 0;
        char quote = 0;
        for (int i = openIdx; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return code.substring(openIdx + 1, i);
            }
        }
        return null;
    }

    private static String stripJavaComments(String code) {
        StringBuilder out = new StringBuilder(code.length());
        char quote = 0;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == '\\' && i + 1 < code.length()) {
                    out.append(code.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '/' && i + 1 < code.length() && code.charAt(i + 1) == '/') {
                while (i < code.length() && code.charAt(i) != '\n') i++;
                out.append('\n');
            } else if (c == '/' && i + 1 < code.length() && code.charAt(i + 1) == '*') {
                int close = code.indexOf("*/", i + 2);
                i = close < 0 ? code.length() : close + 1;
                out.append(' ');
            } else {
                if (c == '"' || c == '\'') quote = c;
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String text(String value) {
        return value.trim().replaceAll("\\s+", " ");
    }

    private static String markerCheck(Matcher marker) {
        return (marker.group(1).equals("label") ? "visible label: " : "visible heading: ") + text(marker.group(2));
    }

    private static void addPage(Map<String, String> pages, String path, String check, Path source) {
        pages.put(path, "## Scenario: Open " + path + " and verify " + check + "\n- Source: " + source
                + "\n- Open " + path + "\n- Expected: page path: " + path + "\n- Expected: " + check + "\n\n");
    }
}
