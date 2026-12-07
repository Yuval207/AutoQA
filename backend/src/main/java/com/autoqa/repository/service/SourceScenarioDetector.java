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

    // JS / TS / React / Express patterns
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
    private static final Pattern JSX_ATTR_EXPR = Pattern.compile("=\\s*\\{(?:[^{}]|\\{(?:[^{}]|\\{[^{}]*\\})*\\})*\\}");
    private static final Pattern AUTH_REDIRECT = Pattern.compile(
            "(?s)if\\s*\\([^)]*!\\s*(?:user|currentUser|session|token|isAuthenticated)\\b[^)]*\\)\\s*\\{?\\s*(?:return\\s+)?(?:router\\.(?:push|replace)\\s*\\(|redirect\\s*\\(|<Navigate\\b)");
    private static final Pattern MARKER = Pattern.compile("<(h[1-3]|label)\\b[^>]*>\\s*([^\\s<>{}&\"][^<>{}&\"]{0,99}?)\\s*</\\1>");
    private static final Pattern TITLE = Pattern.compile("(?i)<title>\\s*([^<>{}&%]+?)\\s*</title>");
    private static final Pattern RETURN = Pattern.compile("(?:\\breturn|=>)\\s*\\(?\\s*<");
    private static final Pattern NEXT_APP_PAGE = Pattern.compile("^(?:(.+?)/)?(?:src/)?app/(?:(.+)/)?page\\.(?:tsx|jsx|ts|js)$");
    private static final Pattern NEXT_PAGES_FILE = Pattern.compile("^(?:(.+?)/)?(?:src/)?pages/(.+)\\.(?:tsx|jsx|ts|js)$");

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

    // Java Spring Boot @RestController patterns
    private static final Pattern JAVA_CLASS_MAPPING = Pattern.compile("@RequestMapping\\(\\s*(?:value\\s*=\\s*|path\\s*=\\s*)?\"(/[^\"]*)\"");
    private static final Pattern JAVA_GET_MAPPING = Pattern.compile(
            "@GetMapping(?:\\(\\s*(?:value\\s*=\\s*|path\\s*=\\s*)?\"([^\"]*)\"[^)]*\\)|\\s*(?=\\R|\\s*public))\\s*"
            + "((?:@[\\w.]+(?:\\([^)]*\\))?\\s*)*)public\\s+[^{;]+?\\(([^)]*)\\)");
    private static final Pattern JAVA_AUTH_GUARD = Pattern.compile("@(?:PreAuthorize|Secured|RolesAllowed|AuthenticationPrincipal)\\b|\\bPrincipal\\b");

    String generate(Path root, String projectName) throws IOException {
        Set<Path> jsSources = new LinkedHashSet<>();
        Set<Path> pySources = new LinkedHashSet<>();
        Set<Path> javaSources = new LinkedHashSet<>();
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
                if (Files.size(file) > MAX_SOURCE_BYTES) continue;
                if (name.matches(".*\\.(?:jsx?|tsx?)") && !name.matches(".*\\.(?:test|spec|stories|min|bundle|chunk|d)\\..*")) {
                    jsSources.add(file.normalize());
                } else if (name.endsWith(".py") && !name.startsWith("test_") && !name.endsWith("_test.py")
                        && !Set.of("conftest.py", "setup.py", "__init__.py").contains(name)) {
                    pySources.add(file.normalize());
                } else if (name.endsWith(".java") && !name.matches(".*(?:Test|Tests|IT)\\.java")) {
                    javaSources.add(file.normalize());
                } else if (name.equals("index.html")) {
                    Path dir = file.getParent();
                    if (dir.getFileName().toString().equals("public")) dir = dir.getParent();
                    if (!dir.equals(root) && !Files.isRegularFile(dir.resolve("package.json"))) continue;
                    String html = Files.readString(file);
                    Matcher marker = MARKER.matcher(html);
                    Matcher title = TITLE.matcher(html);
                    if (marker.find()) addPage(pages, "/", markerCheck(marker), root.relativize(file));
                    else if (title.find()) addPage(pages, "/", "page title: " + text(title.group(1)), root.relativize(file));
                }
            }
        }

        Map<String, String> endpoints = new TreeMap<>();
        scanJsAndReactSources(root, jsSources, pages, endpoints);
        scanPythonSources(root, pySources, endpoints);
        scanJavaSources(root, javaSources, endpoints);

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
            String raw = Files.readString(file);
            sourceCache.put(file, raw);

            // 1. Next.js App Router / Pages Router file-based routes
            String nextRoute = resolveNextJsRoute(root, file);
            if (nextRoute != null) {
                String check = extractUnconditionalMarker(raw);
                if (check != null) {
                    addPage(pages, nextRoute, check, root.relativize(file));
                }
            }

            // 2. Express GET routes & React Router <Routes>
            String code = raw.contains("/*") ? STANDALONE_COMMENT.matcher(raw).replaceAll("") : raw;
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
                        String check = extractUnconditionalMarker(view);
                        if (check != null) addPage(pages, path, check, root.relativize(component));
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

    private static String resolveNextJsRoute(Path root, Path file) {
        String relSlash = root.relativize(file).toString().replace('\\', '/');
        Matcher appMatcher = NEXT_APP_PAGE.matcher(relSlash);
        if (appMatcher.matches()) {
            Path serviceRoot = appMatcher.group(1) == null ? root : root.resolve(appMatcher.group(1));
            if (!isNextServiceRoot(serviceRoot)) return null;
            String sub = appMatcher.group(2);
            if (sub == null || sub.isEmpty()) return "/";
            List<String> cleanSegments = new ArrayList<>();
            for (String seg : sub.split("/")) {
                if (seg.isEmpty()) continue;
                // Route group like (auth) -> omitted from URL path
                if (seg.startsWith("(") && seg.endsWith(")") && !seg.startsWith("(.")) continue;
                // Dynamic [id], parallel @slot, private _folder, or intercepting (.)route -> skip
                if (seg.startsWith("[") || seg.startsWith("@") || seg.startsWith("_") || seg.startsWith("(.")) {
                    return null;
                }
                cleanSegments.add(seg);
            }
            return "/" + String.join("/", cleanSegments);
        }

        Matcher pagesMatcher = NEXT_PAGES_FILE.matcher(relSlash);
        if (pagesMatcher.matches()) {
            Path serviceRoot = pagesMatcher.group(1) == null ? root : root.resolve(pagesMatcher.group(1));
            if (!isNextServiceRoot(serviceRoot)) return null;
            String sub = pagesMatcher.group(2);
            if (sub.startsWith("api/")) return null;
            String[] parts = sub.split("/");
            List<String> cleanSegments = new ArrayList<>();
            for (int i = 0; i < parts.length; i++) {
                String seg = parts[i];
                if (seg.isEmpty()) continue;
                if (seg.startsWith("_") || seg.startsWith("[") || seg.equals("404") || seg.equals("500")) {
                    return null;
                }
                if (i == parts.length - 1 && seg.equals("index")) continue;
                cleanSegments.add(seg);
            }
            return "/" + String.join("/", cleanSegments);
        }
        return null;
    }

    private static boolean isNextServiceRoot(Path dir) {
        if (Files.exists(dir.resolve("next.config.js")) || Files.exists(dir.resolve("next.config.mjs"))
                || Files.exists(dir.resolve("next.config.ts")) || Files.exists(dir.resolve("next.config.mts"))) {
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

    private static String extractUnconditionalMarker(String rawView) {
        String cleaned = BLOCK_AND_JSX_COMMENT.matcher(rawView).replaceAll("");
        if (AUTH_REDIRECT.matcher(cleaned).find()) {
            return null;
        }
        // Strip attribute value braces (e.g. onSubmit={handleSubmit}, className={...}) so only child conditionals remain
        String sanitized = JSX_ATTR_EXPR.matcher(cleaned).replaceAll("=\"\"");
        List<int[]> returns = new ArrayList<>();
        Matcher render = RETURN.matcher(sanitized);
        while (render.find()) {
            returns.add(new int[]{render.start(), render.end()});
        }
        for (int i = 0; i < returns.size(); i++) {
            int start = returns.get(i)[0];
            int afterOpen = returns.get(i)[1];
            int nextReturn = (i + 1 < returns.size()) ? returns.get(i + 1)[0] : sanitized.length();
            int conditionalBrace = sanitized.indexOf('{', afterOpen);
            int limit = conditionalBrace < 0 ? nextReturn : Math.min(conditionalBrace, nextReturn);
            Matcher marker = MARKER.matcher(sanitized).region(start, limit);
            if (marker.find()) {
                return markerCheck(marker);
            }
        }
        return null;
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

                // Try `from pkg.sub import mod` -> pkg/sub/mod.py AND `from pkg.mod import router` -> pkg/mod.py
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

    private static void scanJavaSources(Path root, Set<Path> javaSources, Map<String, String> endpoints) throws IOException {
        for (Path file : javaSources) {
            String raw = Files.readString(file);
            if (!raw.contains("@RestController") || !raw.contains("@GetMapping")) continue;
            String clean = BLOCK_AND_JSX_COMMENT.matcher(raw).replaceAll("").replaceAll("(?m)^\\s*//.*$", "");
            String classPrefix = "";
            Matcher cm = JAVA_CLASS_MAPPING.matcher(clean);
            if (cm.find()) {
                classPrefix = cm.group(1);
            }
            Matcher gm = JAVA_GET_MAPPING.matcher(clean);
            while (gm.find()) {
                String subPath = gm.group(1) != null ? gm.group(1) : "";
                String annotations = gm.group(2) != null ? gm.group(2) : "";
                String params = gm.group(3) != null ? gm.group(3) : "";
                String full = combinePrefixAndRoute(classPrefix, subPath);
                if (full.contains("{") || JAVA_AUTH_GUARD.matcher(annotations).find() || JAVA_AUTH_GUARD.matcher(params).find()) {
                    continue;
                }
                if (full.matches(PATH)) {
                    addEndpoint(endpoints, full, false, root.relativize(file));
                }
            }
        }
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
