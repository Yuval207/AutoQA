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
            ".nuxt", "out", "coverage", "__tests__", "tests", "test", "fixtures", "examples", "docs", "stories",
            "__mocks__", "e2e", "cypress", "vendor", ".venv", "venv", "alembic", "migrations", "__pycache__", ".pytest_cache");
    private static final long MAX_SOURCE_BYTES = 512L * 1024;
    private static final String PATH = "(/[\\w./~-]*)";

    // JS / TS / React / Express / Next.js patterns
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
    private static final Pattern BLOCK_AND_JSX_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/|\\{/\\*.*?\\*/\\}");
    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)^\\h*//.*$");
    private static final Pattern AUTH_REDIRECT = Pattern.compile(
            "(?s)if\\s*\\([^)]*!\\s*(?:user|currentUser|session|token|isAuthenticated)\\b[^)]*\\)\\s*\\{?\\s*(?:return\\s+)?(?:router\\.(?:push|replace)\\s*\\(|redirect\\s*\\(|<Navigate\\b)");
    private static final Pattern MARKER = Pattern.compile(
            "<(h[1-3]|label)\\b[^>]*>\\s*(?:<[A-Z]\\w*\\b[^>]*/>\\s*)*(?!\\s*</)([^\\s<>{}\"][^<>{}\"]{0,99}?)\\s*</\\1>");
    private static final Pattern ENTITY = Pattern.compile("&(?:#\\d+|#x[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]+);");
    private static final Pattern TITLE = Pattern.compile("(?i)<title>\\s*([^<>{}&%]+?)\\s*</title>");
    private static final Pattern RETURN = Pattern.compile("(?:\\breturn|=>)\\s*\\(?\\s*<");
    private static final Pattern EXPORT_DEFAULT_FN = Pattern.compile("(?m)^\\s*export\\s+default\\s+(?:async\\s+)?function\\b");
    private static final Pattern NEXT_PAGE_FILE = Pattern.compile("^page\\.(?:jsx?|tsx?)$");
    private static final Pattern NEXT_METADATA_TITLE = Pattern.compile("(?s)\\bmetadata\\b.*?\\btitle\\s*:\\s*[\"']([^\"'{}\\r\\n]{1,120})[\"']");

    // Python FastAPI / Flask patterns
    private static final Pattern PY_DOCSTRING = Pattern.compile("(?s)\"\"\".*?\"\"\"|'''.*?'''");
    private static final Pattern PY_LINE_COMMENT = Pattern.compile("(?m)^\\s*#.*$");
    private static final Pattern PY_CONST = Pattern.compile("(?m)^\\s*([A-Z][A-Z0-9_]+)\\s*(?::\\s*[^=\\n]+)?=\\s*['\"](/[^'\"]*)['\"]");
    private static final Pattern PY_FROM_IMPORT_MODULES = Pattern.compile("(?m)^\\s*from\\s+([.\\w]+)\\s+import\\s+([^\\n#(]+)");
    private static final Pattern PY_INCLUDE_ROUTER = Pattern.compile(
            "app\\.include_router\\(\\s*([\\w.]+)(?:\\s*,[^)]*?prefix\\s*=\\s*(f?['\"][^'\"]*['\"]))?[^)]*\\)");
    private static final Pattern PY_REGISTER_BLUEPRINT = Pattern.compile(
            "app\\.register_blueprint\\(\\s*([\\w.]+)(?:\\s*,[^)]*?url_prefix\\s*=\\s*(['\"][^'\"]*['\"]))?[^)]*\\)");
    private static final Pattern PY_ROUTE_DECORATOR = Pattern.compile(
            "(?m)^\\s*@(\\w+)\\.(get|route)\\(\\s*['\"]([^'\"]*)['\"]([^)]*)\\)\\s*\\R"
            + "((?:\\s*@[^\\n]+\\R)*)\\s*(?:async\\s+)?def\\s+\\w+\\s*\\((.*?)\\)\\s*(?:->[^:]+)?:",
            Pattern.DOTALL);
    private static final Pattern PY_AUTH_DEP = Pattern.compile(
            "(?:get_current_user(?!_optional)|get_current_active_user|get_current_superuser|oauth2_scheme|HTTPBearer|Security\\s*\\(|verify_token|require_auth)");
    private static final Pattern PY_AUTH_DECORATOR = Pattern.compile("@(?:login_required|jwt_required|auth_required)\\b");
    private static final Pattern PY_NON_JSON_RESPONSE = Pattern.compile(
            "response_class\\s*=\\s*(?:HTMLResponse|PlainTextResponse|RedirectResponse|FileResponse|StreamingResponse)");
    private static final Set<String> PY_INJECTED_TYPES = Set.of(
            "Request", "Response", "BackgroundTasks", "WebSocket", "HTTPConnection", "SecurityScopes");

    // Java Spring Boot @RestController patterns
    private static final Pattern SPRING_REST_CONTROLLER = Pattern.compile("@RestController\\b");
    private static final Pattern SPRING_CLASS_DECL = Pattern.compile("\\bclass\\s+\\w+");
    private static final Pattern SPRING_REQUEST_MAPPING = Pattern.compile("@RequestMapping\\s*\\(");
    private static final Pattern SPRING_GET_MAPPING = Pattern.compile("@(GetMapping|RequestMapping)\\b");
    private static final Pattern SPRING_PATH_ARG = Pattern.compile(
            "^\\s*\"([^\"]*)\"|\\b(?:value|path)\\s*=\\s*\\{?\\s*\"([^\"]*)\"|\\{\\s*\"([^\"]*)\"");
    private static final Pattern SPRING_REQUIRED_PARAM_ANN = Pattern.compile("@(RequestParam|RequestHeader)\\b");
    private static final Pattern SPRING_FORBIDDEN_PARAM = Pattern.compile(
            "@(?:PathVariable|RequestBody|AuthenticationPrincipal|RequestAttribute)\\b|\\b(?:Principal|Authentication)\\b");
    private static final Pattern SPRING_NON_JSON_PRODUCES = Pattern.compile(
            "TEXT_PLAIN|TEXT_HTML|TEXT_EVENT_STREAM|OCTET_STREAM|IMAGE_|APPLICATION_PDF|APPLICATION_XML|text/plain|text/html|text/event-stream|application/octet-stream");
    private static final Pattern SPRING_NON_JSON_RETURN = Pattern.compile(
            "^(?:void|Void|String|CharSequence|byte\\s*\\[\\s*\\]|Resource|InputStreamResource|SseEmitter|ModelAndView|StreamingResponseBody"
            + "|ResponseEntity\\s*<\\s*(?:Void|String|CharSequence|byte\\s*\\[\\s*\\]|Resource|InputStreamResource|StreamingResponseBody|\\?)\\s*>)$");
    private static final Pattern SECURITY_ANNOTATION = Pattern.compile("@(?:PreAuthorize|Secured|RolesAllowed)\\b");

    String generate(Path rawRoot, String projectName) throws IOException {
        Path root = rawRoot.normalize();
        Set<Path> jsSources = new LinkedHashSet<>();
        Set<Path> pySources = new LinkedHashSet<>();
        List<Path> javaSources = new ArrayList<>();
        Map<String, String> pages = new TreeMap<>();
        boolean hasMainBackend = Files.isDirectory(root.resolve("backend"))
                || Files.isDirectory(root.resolve("server"))
                || Files.isDirectory(root.resolve("api"));

        try (var walk = RepositoryAnalyzer.walkSkipping(root, 12, SKIP)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                if (Files.size(file) > MAX_SOURCE_BYTES) continue;
                Path normFile = file.normalize();
                Path rel = root.relativize(normFile);
                if (hasMainBackend && rel.getNameCount() > 1) {
                    String top = rel.getName(0).toString().toLowerCase(Locale.ROOT);
                    if (top.startsWith("demo-") || top.startsWith("sample-") || top.startsWith("demo_") || top.startsWith("sample_")) {
                        continue;
                    }
                }
                String name = normFile.getFileName().toString();
                if (name.matches(".*\\.(?:jsx?|tsx?)") && !name.matches(".*\\.(?:test|spec|stories|min|bundle|chunk|d)\\..*")) {
                    jsSources.add(normFile);
                } else if (name.endsWith(".py") && !name.startsWith("test_") && !name.endsWith("_test.py")
                        && !Set.of("conftest.py", "setup.py", "__init__.py").contains(name)) {
                    pySources.add(normFile);
                } else if (name.endsWith(".java") && !name.matches(".*(?:Test|Tests|IT)\\.java$")) {
                    javaSources.add(normFile);
                } else if (name.equals("index.html")) {
                    Path dir = normFile.getParent();
                    if (dir.getFileName() != null && dir.getFileName().toString().equals("public")) dir = dir.getParent();
                    if (dir == null || (!dir.equals(root) && !Files.isRegularFile(dir.resolve("package.json")))) continue;
                    String html = Files.readString(normFile);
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

        Map<String, String> endpoints = new TreeMap<>();
        scanJsAndReactSources(root, jsSources, pages, endpoints);
        scanPythonSources(root, pySources, endpoints);
        for (Path javaFile : javaSources) {
            detectSpringEndpoints(javaFile, root, endpoints);
        }

        StringBuilder spec = new StringBuilder();
        if (!endpoints.isEmpty()) spec.append("# Feature: ").append(projectName).append(" Endpoints\n\n").append(String.join("", endpoints.values()));
        if (!pages.isEmpty()) spec.append("# Feature: ").append(projectName).append(" Views\n\n").append(String.join("", pages.values()));
        return spec.toString();
    }

    private static void scanJsAndReactSources(Path root, Set<Path> sources, Map<String, String> pages,
                                              Map<String, String> endpoints) throws IOException {
        Map<Path, Set<String>> mounts = new HashMap<>();
        Map<Path, String> sourceCache = new HashMap<>();
        record Handler(Path file, String receiver, String path, boolean json) {}
        List<Handler> handlers = new ArrayList<>();

        for (Path file : sources) {
            String rawCode = Files.readString(file);
            sourceCache.put(file, rawCode);

            detectNextRoute(file, rawCode, root, pages);

            String code = rawCode.contains("/*") ? STANDALONE_COMMENT.matcher(rawCode).replaceAll("") : rawCode;
            Matcher get = GET.matcher(code);
            while (get.find()) handlers.add(new Handler(file, get.group(1), get.group(2), declaresJson(code, get.end())));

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
                        String view = sourceCache.get(component);
                        if (view == null) {
                            view = Files.readString(component);
                            sourceCache.put(component, view);
                        }
                        extractUnconditionalMarker(view)
                                .ifPresent(check -> addPage(pages, path, check, root.relativize(component)));
                    }
                    route.region(route.end(), route.regionEnd());
                }
            }
        }

        for (Handler handler : handlers) {
            Set<String> prefixes = handler.receiver().equals("app") ? Set.of("") : mounts.getOrDefault(handler.file(), Set.of());
            for (String prefix : prefixes) {
                String path = (prefix + handler.path()).replaceAll("/{2,}", "/");
                addEndpoint(endpoints, path, handler.json(), root.relativize(handler.file()));
            }
        }
    }

    private static void detectNextRoute(Path file, String rawCode, Path root, Map<String, String> pages) {
        String fileName = file.getFileName().toString();
        if (NEXT_PAGE_FILE.matcher(fileName).matches()) {
            Path appDir = findNextRouterDir(file.getParent(), root, "app");
            if (appDir != null) {
                Path rel = appDir.relativize(file.getParent());
                List<String> segments = new ArrayList<>();
                if (!rel.toString().isEmpty()) {
                    for (Path part : rel) {
                        String seg = part.toString();
                        if (seg.isEmpty()) continue;
                        if (seg.startsWith("(") && seg.endsWith(")") && !seg.startsWith("(.")) continue;
                        if (seg.startsWith("[") || seg.startsWith("@") || seg.startsWith("_") || seg.startsWith("(.")) {
                            return;
                        }
                        segments.add(seg);
                    }
                }
                String routePath = "/" + String.join("/", segments);
                Optional<String> check = extractUnconditionalMarker(rawCode);
                if (check.isPresent()) {
                    addPage(pages, routePath, check.get(), root.relativize(file));
                } else if ("/".equals(routePath) && !hasAuthRedirect(rawCode)) {
                    extractNextMetadataTitle(rawCode, appDir)
                            .ifPresent(title -> addPage(pages, "/", "page title: " + title, root.relativize(file)));
                }
                return;
            }
        }

        Path pagesDir = findNextRouterDir(file.getParent(), root, "pages");
        if (pagesDir != null) {
            Path relFile = pagesDir.relativize(file);
            if (relFile.getNameCount() > 0 && "api".equals(relFile.getName(0).toString())) return;
            List<String> segments = new ArrayList<>();
            for (int i = 0; i < relFile.getNameCount(); i++) {
                String seg = relFile.getName(i).toString();
                if (i == relFile.getNameCount() - 1) {
                    seg = seg.replaceFirst("\\.(?:jsx?|tsx?)$", "");
                }
                if (seg.isEmpty()) continue;
                if (seg.startsWith("_") || seg.startsWith("[") || "404".equals(seg) || "500".equals(seg)) {
                    return;
                }
                if (i == relFile.getNameCount() - 1 && "index".equals(seg)) continue;
                segments.add(seg);
            }
            String routePath = "/" + String.join("/", segments);
            if (!pages.containsKey(routePath)) {
                extractUnconditionalMarker(rawCode)
                        .ifPresent(check -> addPage(pages, routePath, check, root.relativize(file)));
            }
        }
    }

    private static Path findNextRouterDir(Path startDir, Path root, String routerFolder) {
        for (Path d = startDir; d != null && d.startsWith(root); d = d.getParent()) {
            if (d.getFileName() != null && routerFolder.equals(d.getFileName().toString())) {
                Path parent = d.getParent();
                if (parent == null || !parent.startsWith(root)) continue;
                if (isNextServiceRoot(parent)) return d;
                if (parent.getFileName() != null && "src".equals(parent.getFileName().toString())) {
                    Path grandParent = parent.getParent();
                    if (grandParent != null && grandParent.startsWith(root) && isNextServiceRoot(grandParent)) {
                        return d;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isNextServiceRoot(Path dir) {
        if (Files.exists(dir.resolve("next.config.js")) || Files.exists(dir.resolve("next.config.mjs"))
                || Files.exists(dir.resolve("next.config.cjs")) || Files.exists(dir.resolve("next.config.ts"))
                || Files.exists(dir.resolve("next.config.mts"))) {
            return true;
        }
        Path pkg = dir.resolve("package.json");
        if (Files.isRegularFile(pkg)) {
            try {
                return Files.readString(pkg).contains("\"next\"");
            } catch (IOException ignored) {}
        }
        return false;
    }

    private static Optional<String> extractNextMetadataTitle(String pageCode, Path appDir) {
        Matcher m = NEXT_METADATA_TITLE.matcher(pageCode);
        if (m.find()) return Optional.of(text(m.group(1)));
        for (String layoutName : List.of("layout.tsx", "layout.jsx", "layout.ts", "layout.js")) {
            Path layout = appDir.resolve(layoutName);
            if (Files.isRegularFile(layout)) {
                try {
                    Matcher lm = NEXT_METADATA_TITLE.matcher(Files.readString(layout));
                    if (lm.find()) return Optional.of(text(lm.group(1)));
                } catch (IOException ignored) {}
            }
        }
        return Optional.empty();
    }

    private static boolean hasAuthRedirect(String rawView) {
        String cleaned = LINE_COMMENT.matcher(BLOCK_AND_JSX_COMMENT.matcher(rawView).replaceAll("")).replaceAll("");
        return AUTH_REDIRECT.matcher(cleaned).find();
    }

    private static Optional<String> extractUnconditionalMarker(String rawView) {
        String cleaned = LINE_COMMENT.matcher(BLOCK_AND_JSX_COMMENT.matcher(rawView).replaceAll("")).replaceAll("");
        if (AUTH_REDIRECT.matcher(cleaned).find()) {
            return Optional.empty();
        }

        Optional<String> defaultFnBody = extractDefaultExportFunctionBody(cleaned);
        String scope = defaultFnBody.orElse(cleaned);
        boolean scopedToBody = defaultFnBody.isPresent();

        Matcher render = RETURN.matcher(scope);
        while (render.find()) {
            int matchStart = render.start();
            boolean isReturnKeyword = scope.startsWith("return", matchStart);
            if (scopedToBody && !isReturnKeyword) {
                continue;
            }
            if (!isTopLevelInScope(scope, matchStart, scopedToBody) || isInlineConditionalReturn(scope, matchStart)) {
                continue;
            }
            int jsxLt = render.end() - 1;
            String unconditionalJsx = extractUnconditionalJsx(scope, jsxLt);
            Matcher marker = MARKER.matcher(unconditionalJsx);
            while (marker.find()) {
                if (!ENTITY.matcher(marker.group(2)).find()) {
                    return Optional.of(markerCheck(marker));
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> extractDefaultExportFunctionBody(String code) {
        Matcher m = EXPORT_DEFAULT_FN.matcher(code);
        if (!m.find()) return Optional.empty();
        int openParen = code.indexOf('(', m.end());
        if (openParen < 0) return Optional.empty();
        int closeParen = findMatchingDelimiter(code, openParen, '(', ')');
        if (closeParen < 0) return Optional.empty();
        int openBrace = code.indexOf('{', closeParen + 1);
        if (openBrace < 0) return Optional.empty();
        int closeBrace = findMatchingDelimiter(code, openBrace, '{', '}');
        if (closeBrace < 0) return Optional.empty();
        return Optional.of(code.substring(openBrace + 1, closeBrace));
    }

    private static int findMatchingDelimiter(String code, int openIdx, char openCh, char closeCh) {
        int depth = 0;
        char quote = 0;
        for (int i = openIdx; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote || (c == '\n' && quote != '`')) quote = 0;
            } else if (c == '"' || c == '\'' || c == '`') {
                quote = c;
            } else if (c == openCh) {
                depth++;
            } else if (c == closeCh && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isTopLevelInScope(String scope, int target, boolean scopedToBody) {
        int braceDepth = 0;
        int parenDepth = 0;
        char quote = 0;
        for (int i = 0; i < target; i++) {
            char c = scope.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote || (c == '\n' && quote != '`')) quote = 0;
            } else if (c == '"' || c == '\'' || c == '`') {
                quote = c;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                if (braceDepth > 0) braceDepth--;
            } else if (c == '(') {
                parenDepth++;
            } else if (c == ')') {
                if (parenDepth > 0) parenDepth--;
            }
        }
        if (parenDepth != 0) return false;
        return scopedToBody ? braceDepth == 0 : braceDepth <= 1;
    }

    private static boolean isInlineConditionalReturn(String scope, int returnStart) {
        int i = returnStart - 1;
        while (i >= 0 && Character.isWhitespace(scope.charAt(i))) i--;
        if (i < 0) return false;
        if (i >= 3 && "else".equals(scope.substring(i - 3, i + 1))
                && (i - 4 < 0 || !Character.isJavaIdentifierPart(scope.charAt(i - 4)))) {
            return true;
        }
        if (scope.charAt(i) == ')') {
            int depth = 1;
            int j = i - 1;
            for (; j >= 0 && depth > 0; j--) {
                char c = scope.charAt(j);
                if (c == ')') depth++;
                else if (c == '(') depth--;
            }
            while (j >= 0 && Character.isWhitespace(scope.charAt(j))) j--;
            if (j >= 1 && "if".equals(scope.substring(j - 1, j + 1))
                    && (j - 2 < 0 || !Character.isJavaIdentifierPart(scope.charAt(j - 2)))) {
                return true;
            }
        }
        return false;
    }

    private static String extractUnconditionalJsx(String code, int jsxStart) {
        StringBuilder out = new StringBuilder();
        int tagDepth = 0;
        boolean inTag = false;
        boolean closingTag = false;
        int attrBraceDepth = 0;
        int childBraceDepth = 0;
        char quote = 0;
        char prevTagNonWs = 0;

        for (int i = jsxStart; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (childBraceDepth == 0) out.append(c);
                if (c == '\\') {
                    if (i + 1 < code.length() && childBraceDepth == 0) out.append(code.charAt(i + 1));
                    i++;
                } else if (c == quote || (c == '\n' && quote != '`')) {
                    quote = 0;
                }
                continue;
            }

            if (childBraceDepth > 0) {
                if (c == '"' || c == '\'' || c == '`') {
                    quote = c;
                } else if (c == '{') {
                    childBraceDepth++;
                } else if (c == '}') {
                    childBraceDepth--;
                    if (childBraceDepth == 0) {
                        out.append("{}");
                    }
                }
                continue;
            }

            if (inTag) {
                out.append(c);
                if (c == '"' || c == '\'' || c == '`') {
                    quote = c;
                } else if (c == '{') {
                    attrBraceDepth++;
                } else if (c == '}') {
                    if (attrBraceDepth > 0) attrBraceDepth--;
                } else if (c == '>' && attrBraceDepth == 0) {
                    inTag = false;
                    if (closingTag) {
                        tagDepth--;
                    } else if (prevTagNonWs != '/') {
                        tagDepth++;
                    }
                    if (tagDepth <= 0) {
                        break;
                    }
                }
                if (!Character.isWhitespace(c) && attrBraceDepth == 0) {
                    prevTagNonWs = c;
                }
                continue;
            }

            if (c == '<') {
                inTag = true;
                closingTag = (i + 1 < code.length() && code.charAt(i + 1) == '/');
                prevTagNonWs = '<';
                out.append(c);
            } else if (c == '{') {
                childBraceDepth = 1;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static void scanPythonSources(Path root, Set<Path> pySources, Map<String, String> endpoints) throws IOException {
        if (pySources.isEmpty()) return;
        Map<Path, String> cleanedCode = new LinkedHashMap<>();
        Map<String, String> pyConstants = new HashMap<>();

        for (Path file : pySources) {
            String raw = Files.readString(file);
            String noDocs = PY_DOCSTRING.matcher(raw).replaceAll("\"\"");
            String clean = PY_LINE_COMMENT.matcher(noDocs).replaceAll("");
            cleanedCode.put(file, clean);

            Matcher cm = PY_CONST.matcher(clean);
            while (cm.find()) {
                pyConstants.putIfAbsent(cm.group(1), cm.group(2));
            }
        }

        Map<Path, Set<String>> routerMounts = new HashMap<>();
        for (var entry : cleanedCode.entrySet()) {
            Path file = entry.getKey();
            String code = entry.getValue();
            if (!code.contains("include_router") && !code.contains("register_blueprint")) continue;

            Map<String, Path> pyImports = resolvePythonImports(file, code, pySources);
            Matcher inc = PY_INCLUDE_ROUTER.matcher(code);
            while (inc.find()) {
                Path targetFile = resolveRouterTarget(inc.group(1), pyImports);
                String prefix = evalPythonPrefix(inc.group(2), pyConstants);
                if (targetFile != null && prefix != null) {
                    routerMounts.computeIfAbsent(targetFile, k -> new TreeSet<>()).add(prefix);
                }
            }
            Matcher bp = PY_REGISTER_BLUEPRINT.matcher(code);
            while (bp.find()) {
                Path targetFile = resolveRouterTarget(bp.group(1), pyImports);
                String prefix = evalPythonPrefix(bp.group(2), pyConstants);
                if (targetFile != null && prefix != null) {
                    routerMounts.computeIfAbsent(targetFile, k -> new TreeSet<>()).add(prefix);
                }
            }
        }

        for (var entry : cleanedCode.entrySet()) {
            Path file = entry.getKey();
            String code = entry.getValue();
            boolean isFastApi = code.contains("FastAPI") || code.contains("APIRouter") || code.contains("fastapi");
            boolean isFlask = code.contains("Flask") || code.contains("Blueprint") || code.contains("flask");
            if (!isFastApi && !isFlask) continue;
            boolean definesRootApp = code.contains("FastAPI(") || code.contains("Flask(");

            Matcher m = PY_ROUTE_DECORATOR.matcher(code);
            while (m.find()) {
                String receiver = m.group(1);
                String kind = m.group(2);
                String routePath = m.group(3);
                String decoratorArgs = m.group(4) != null ? m.group(4) : "";
                String extraDecorators = m.group(5) != null ? m.group(5) : "";
                String params = m.group(6) != null ? m.group(6) : "";

                if ("route".equals(kind) && decoratorArgs.contains("methods")
                        && !decoratorArgs.contains("'GET'") && !decoratorArgs.contains("\"GET\"")) {
                    continue;
                }
                if (routePath.contains("{") || routePath.contains("<") || (!routePath.isEmpty() && !routePath.startsWith("/"))) {
                    continue;
                }
                if (PY_AUTH_DEP.matcher(params).find() || PY_AUTH_DECORATOR.matcher(extraDecorators).find()) {
                    continue;
                }
                if (isFastApi && hasRequiredFastApiQueryParam(params)) {
                    continue;
                }

                boolean isJson = isFastApi && !PY_NON_JSON_RESPONSE.matcher(decoratorArgs).find();
                Set<String> prefixes = ("app".equals(receiver) && definesRootApp)
                        ? Set.of("")
                        : routerMounts.getOrDefault(file, Set.of());

                for (String prefix : prefixes) {
                    String fullPath = combinePrefixAndRoute(prefix, routePath);
                    if (fullPath.matches(PATH)) {
                        addEndpoint(endpoints, fullPath, isJson, root.relativize(file));
                    }
                }
            }
        }
    }

    private static boolean hasRequiredFastApiQueryParam(String rawParams) {
        if (rawParams.isBlank()) return false;
        for (String param : splitTopLevelParams(rawParams)) {
            String p = param.trim();
            if (p.isEmpty() || p.equals("*") || p.equals("/") || p.startsWith("*")) continue;
            if (p.contains("=")) continue; // Has default value or Depends(...)/Query(default=...)
            int colon = p.indexOf(':');
            if (colon < 0) {
                if ("self".equals(p) || "cls".equals(p)) continue;
                return true;
            }
            String name = p.substring(0, colon).trim();
            if ("self".equals(name) || "cls".equals(name)) continue;
            String typeName = p.substring(colon + 1).trim();
            int dot = typeName.lastIndexOf('.');
            if (dot >= 0) typeName = typeName.substring(dot + 1).trim();
            if (!PY_INJECTED_TYPES.contains(typeName)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitTopLevelParams(String params) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                if (depth > 0) depth--;
            } else if (c == ',' && depth == 0) {
                result.add(params.substring(start, i));
                start = i + 1;
            }
        }
        result.add(params.substring(start));
        return result;
    }

    private static Map<String, Path> resolvePythonImports(Path file, String code, Set<Path> pySources) {
        Map<String, Path> imports = new HashMap<>();
        Matcher m = PY_FROM_IMPORT_MODULES.matcher(code);
        while (m.find()) {
            String fromMod = m.group(1).trim();
            String[] names = m.group(2).split(",");
            for (String rawName : names) {
                String part = rawName.trim();
                if (part.isEmpty()) continue;
                String[] aliasSplit = part.split("\\s+as\\s+");
                String imported = aliasSplit[0].trim();
                String localName = aliasSplit.length > 1 ? aliasSplit[1].trim() : imported;

                Path asSubmodule = findPythonModule(file, fromMod + "." + imported, pySources);
                if (asSubmodule != null) {
                    imports.put(localName, asSubmodule);
                } else {
                    Path asModuleSymbol = findPythonModule(file, fromMod, pySources);
                    if (asModuleSymbol != null) {
                        imports.put(localName, asModuleSymbol);
                    }
                }
            }
        }
        return imports;
    }

    private static Path findPythonModule(Path fromFile, String dottedModule, Set<Path> pySources) {
        int leadingDots = 0;
        while (leadingDots < dottedModule.length() && dottedModule.charAt(leadingDots) == '.') {
            leadingDots++;
        }
        String relMod = dottedModule.substring(leadingDots).replace('.', '/') + ".py";
        if (leadingDots > 0) {
            Path base = fromFile.getParent();
            for (int i = 1; i < leadingDots && base != null; i++) {
                base = base.getParent();
            }
            if (base != null) {
                Path candidate = base.resolve(relMod).normalize();
                if (pySources.contains(candidate)) return candidate;
            }
            return null;
        }
        for (Path base = fromFile.getParent(); base != null; base = base.getParent()) {
            Path candidate = base.resolve(relMod).normalize();
            if (pySources.contains(candidate)) return candidate;
        }
        return null;
    }

    private static Path resolveRouterTarget(String expr, Map<String, Path> pyImports) {
        if (pyImports.containsKey(expr)) return pyImports.get(expr);
        int dot = expr.indexOf('.');
        if (dot > 0) {
            return pyImports.get(expr.substring(0, dot));
        }
        return null;
    }

    private static String evalPythonPrefix(String rawExpr, Map<String, String> pyConstants) {
        if (rawExpr == null) return "";
        String expr = rawExpr.trim();
        boolean isFString = expr.startsWith("f\"") || expr.startsWith("f'");
        if (isFString) expr = expr.substring(1);
        if ((expr.startsWith("\"") && expr.endsWith("\"")) || (expr.startsWith("'") && expr.endsWith("'"))) {
            expr = expr.substring(1, expr.length() - 1);
        }
        if (isFString && expr.contains("{")) {
            Matcher interp = Pattern.compile("\\{(?:\\w+\\.)?([A-Z][A-Z0-9_]+)\\}").matcher(expr);
            StringBuilder sb = new StringBuilder();
            while (interp.find()) {
                String val = pyConstants.get(interp.group(1));
                if (val == null) return null;
                interp.appendReplacement(sb, Matcher.quoteReplacement(val));
            }
            interp.appendTail(sb);
            expr = sb.toString();
            if (expr.contains("{") || expr.contains("}")) return null;
        }
        return expr;
    }

    private static String combinePrefixAndRoute(String prefix, String routePath) {
        if (prefix == null || prefix.isEmpty()) {
            return routePath.isEmpty() ? "/" : routePath.replaceAll("/{2,}", "/");
        }
        if (routePath.isEmpty()) {
            return prefix.replaceAll("/{2,}", "/");
        }
        if ("/".equals(routePath)) {
            return (prefix.endsWith("/") ? prefix : prefix + "/").replaceAll("/{2,}", "/");
        }
        return (prefix + "/" + routePath).replaceAll("/{2,}", "/");
    }

    private static void detectSpringEndpoints(Path javaFile, Path root, Map<String, String> endpoints) throws IOException {
        String raw = Files.readString(javaFile);
        if (!raw.contains("@RestController")) return;
        String code = stripJavaComments(raw);
        if (!SPRING_REST_CONTROLLER.matcher(code).find()) return;

        Matcher classDecl = SPRING_CLASS_DECL.matcher(code);
        if (!classDecl.find()) return;
        int classIdx = classDecl.start();
        String classHeader = code.substring(0, classIdx);
        if (SECURITY_ANNOTATION.matcher(classHeader).find()) return;

        String classPrefix = "";
        boolean classNonJson = false;
        Matcher classMapping = SPRING_REQUEST_MAPPING.matcher(classHeader);
        if (classMapping.find()) {
            int openParen = classMapping.end() - 1;
            String args = balancedParens(classHeader, openParen);
            if (args == null) return;
            Optional<String> extracted = extractSpringPath(args);
            if (extracted.isEmpty()) return;
            classPrefix = extracted.get();
            classNonJson = SPRING_NON_JSON_PRODUCES.matcher(args).find();
        }

        Matcher mapping = SPRING_GET_MAPPING.matcher(code);
        while (mapping.find()) {
            if (mapping.start() < classIdx) continue;
            String kind = mapping.group(1);

            // Check preceding method annotations between previous statement boundary and this mapping
            int boundary = Math.max(classIdx, Math.max(code.lastIndexOf(';', mapping.start()),
                    Math.max(code.lastIndexOf('{', mapping.start()), code.lastIndexOf('}', mapping.start()))));
            if (SECURITY_ANNOTATION.matcher(code.substring(boundary, mapping.start())).find()) {
                continue;
            }

            int cursor = skipWhitespace(code, mapping.end());
            String mappingArgs = "";
            if (cursor < code.length() && code.charAt(cursor) == '(') {
                mappingArgs = balancedParens(code, cursor);
                if (mappingArgs == null) continue;
                cursor += mappingArgs.length() + 2;
            }

            if ("RequestMapping".equals(kind) && !mappingArgs.contains("RequestMethod.GET")) {
                continue;
            }

            Optional<String> methodPathOpt = extractSpringPath(mappingArgs);
            if (methodPathOpt.isEmpty()) continue;
            String fullPath = combineSpringPaths(classPrefix, methodPathOpt.get());
            if (fullPath.contains("{") || fullPath.contains("}") || fullPath.contains("*") || !fullPath.matches(PATH)) {
                continue;
            }

            // Skip any trailing annotations after @GetMapping before the method return type
            boolean secured = false;
            while (true) {
                cursor = skipWhitespace(code, cursor);
                if (cursor >= code.length() || code.charAt(cursor) != '@') break;
                int annStart = cursor;
                cursor++;
                while (cursor < code.length() && (Character.isJavaIdentifierPart(code.charAt(cursor)) || code.charAt(cursor) == '.')) {
                    cursor++;
                }
                if (SECURITY_ANNOTATION.matcher(code.substring(annStart, cursor)).find()) {
                    secured = true;
                }
                cursor = skipWhitespace(code, cursor);
                if (cursor < code.length() && code.charAt(cursor) == '(') {
                    String annArgs = balancedParens(code, cursor);
                    if (annArgs == null) {
                        secured = true;
                        break;
                    }
                    cursor += annArgs.length() + 2;
                }
            }
            if (secured) continue;

            int paramOpen = code.indexOf('(', cursor);
            if (paramOpen < 0) continue;
            String sigBeforeParams = code.substring(cursor, paramOpen).trim();
            if (sigBeforeParams.contains(";") || sigBeforeParams.contains("{") || sigBeforeParams.contains("}")) {
                continue;
            }
            String params = balancedParens(code, paramOpen);
            if (params == null) continue;

            if (SPRING_FORBIDDEN_PARAM.matcher(params).find() || !springParamsAreOptional(params)) {
                continue;
            }

            String returnType = extractJavaReturnType(sigBeforeParams);
            boolean isJson = !classNonJson
                    && !SPRING_NON_JSON_PRODUCES.matcher(mappingArgs).find()
                    && !SPRING_NON_JSON_RETURN.matcher(returnType).matches();

            addEndpoint(endpoints, fullPath, isJson, root.relativize(javaFile));
        }
    }

    private static Optional<String> extractSpringPath(String args) {
        String trimmed = args.trim();
        if (trimmed.isEmpty()) return Optional.of("");
        Matcher m = SPRING_PATH_ARG.matcher(trimmed);
        if (m.find()) {
            String path = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            return Optional.of(path);
        }
        if (!trimmed.contains("value") && !trimmed.contains("path") && trimmed.contains("=")) {
            return Optional.of("");
        }
        return Optional.empty();
    }

    private static String combineSpringPaths(String classPrefix, String methodPath) {
        String prefix = classPrefix == null ? "" : classPrefix.trim();
        String sub = methodPath == null ? "" : methodPath.trim();
        if (prefix.isEmpty() && sub.isEmpty()) return "/";
        if (sub.isEmpty()) {
            return (prefix.startsWith("/") ? prefix : "/" + prefix).replaceAll("/{2,}", "/");
        }
        if (prefix.isEmpty()) {
            return (sub.startsWith("/") ? sub : "/" + sub).replaceAll("/{2,}", "/");
        }
        return ("/" + prefix + "/" + sub).replaceAll("/{2,}", "/");
    }

    private static boolean springParamsAreOptional(String params) {
        Matcher m = SPRING_REQUIRED_PARAM_ANN.matcher(params);
        while (m.find()) {
            int cursor = skipWhitespace(params, m.end());
            if (cursor >= params.length() || params.charAt(cursor) != '(') {
                return false;
            }
            String annArgs = balancedParens(params, cursor);
            if (annArgs == null) return false;
            boolean optional = annArgs.matches("(?s).*\\brequired\\s*=\\s*false\\b.*")
                    || annArgs.matches("(?s).*\\bdefaultValue\\s*=.*");
            if (!optional) return false;
        }
        return true;
    }

    private static String extractJavaReturnType(String sigBeforeParams) {
        String cleaned = sigBeforeParams
                .replaceAll("\\b(?:public|protected|private|static|final|synchronized)\\b", " ")
                .trim();
        if (cleaned.startsWith("<")) {
            int angle = findMatchingDelimiter(cleaned, 0, '<', '>');
            if (angle >= 0) cleaned = cleaned.substring(angle + 1).trim();
        }
        cleaned = cleaned.replaceFirst("\\s+\\w+\\s*$", "").trim();
        return cleaned;
    }

    private static int skipWhitespace(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) idx++;
        return idx;
    }

    private static String balancedParens(String code, int openParenIdx) {
        int closeIdx = findMatchingDelimiter(code, openParenIdx, '(', ')');
        return closeIdx < 0 ? null : code.substring(openParenIdx + 1, closeIdx);
    }

    private static String stripJavaComments(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                sb.append(c);
                if (c == '\\' && i + 1 < raw.length()) {
                    sb.append(raw.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                sb.append(c);
            } else if (c == '/' && i + 1 < raw.length() && raw.charAt(i + 1) == '/') {
                while (i < raw.length() && raw.charAt(i) != '\n') i++;
                sb.append('\n');
            } else if (c == '/' && i + 1 < raw.length() && raw.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < raw.length() && !(raw.charAt(i) == '*' && raw.charAt(i + 1) == '/')) {
                    if (raw.charAt(i) == '\n') sb.append('\n');
                    i++;
                }
                i++;
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void addEndpoint(Map<String, String> endpoints, String path, boolean json, Path source) {
        endpoints.putIfAbsent(path, "## Scenario: GET " + path + (json ? " returns JSON" : " returns HTTP 2xx") + "\n- Source: "
                + source + "\n- Send GET " + path + "\n- Expected: HTTP 2xx\n"
                + (json ? "- Expected: JSON response\n" : "") + "\n");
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
