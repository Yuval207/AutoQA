package com.autoqa.repository.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds broad end-to-end coverage for any project from its source code: smoke and responsive checks, page coverage,
 * link navigation, React Native / Expo screen flows, form validation (empty, invalid, boundary, injection, happy path)
 * and API robustness / authentication checks.
 *
 * Every step only targets things that literally exist in the source (routes, placeholders, button text, screen copy,
 * endpoints), so the generated plan can run against the real application without hand-written specs.
 */
final class E2EScenarioGenerator {
    private static final Set<String> SKIP = Set.of("node_modules", ".git", "dist", "build", "target", ".next",
            ".nuxt", "out", "coverage", "__tests__", "tests", "test", "fixtures", "examples", "docs", "stories",
            "__mocks__", "e2e", "cypress", "vendor", ".venv", "venv", "alembic", "migrations", "__pycache__",
            ".pytest_cache", ".expo", "android", "ios", "Pods", ".gradle", ".idea", ".vscode");
    private static final long MAX_SOURCE_BYTES = 512L * 1024;
    private static final int MAX_PAGES = 30;
    private static final int MAX_LINKS = 15;
    private static final int MAX_FORMS = 12;
    private static final int MAX_API = 40;

    static final String VALID_EMAIL = "autoqa.tester@example.com";
    static final String VALID_PASSWORD = "AutoQA#Pass123";
    static final String LONG_INPUT = "A".repeat(300);
    static final String INJECTION = "<script>alert('autoqa-xss')</script><img src=x onerror=alert('autoqa-xss')>";

    // ---- Patterns -------------------------------------------------------------------------------------------
    private static final Pattern IMPORT_DEFAULT = Pattern.compile(
            "(?m)^\\s*import\\s+(\\w+)\\s*(?:,\\s*\\{[^}]*\\})?\\s+from\\s+['\"]([^'\"]+)['\"]"
            + "|(?:const|let|var)\\s+(\\w+)\\s*=\\s*require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern IMPORT_NAMED = Pattern.compile("(?m)^\\s*import\\s*(?:\\w+\\s*,\\s*)?\\{([^}]*)\\}\\s*from\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern JSX_COMMENT = Pattern.compile("(?s)\\{/\\*.*?\\*/\\}|/\\*.*?\\*/");
    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)^\\s*//.*$");
    private static final Pattern INPUT_TAG = Pattern.compile("<(TextInput|input|textarea|Input|TextField|InputField|FormInput|PasswordInput|\\w+Input)\\b");
    private static final Pattern CLICKABLE_TAG = Pattern.compile(
            "<(TouchableOpacity|TouchableHighlight|TouchableWithoutFeedback|TouchableNativeFeedback|Pressable|RectButton|BorderlessButton|button|\\w*Button|a|Link|NavLink)\\b");
    private static final Pattern FORM_TAG = Pattern.compile("<(form|Form)\\b");
    private static final Pattern TEXT_TAG = Pattern.compile("<(Text|h1|h2|h3|h4|p|span|label|Title|Heading|Typography)\\b");
    private static final Pattern TERNARY_LITERAL = Pattern.compile("^\\{\\s*[\\w.!?()\\s]+\\?\\s*(['\"`])([^'\"`]*)\\1\\s*:\\s*(['\"`])([^'\"`{}$]+)\\3\\s*\\}$");
    private static final Pattern BRACED_LITERAL = Pattern.compile("^\\{\\s*(['\"`])([^'\"`{}$]+)\\1\\s*\\}$");
    private static final Pattern HUMAN_TEXT = Pattern.compile("^[\\p{L}\\p{N}][\\p{L}\\p{N} .,!?'\u2019&:/()%+#-]{1,79}$");
    private static final Pattern NAVIGATE_CALL = Pattern.compile("navigat(?:e|ion\\.(?:navigate|push|replace))\\(\\s*['\"](\\w+)['\"]");
    private static final Pattern ON_PRESS_HANDLER = Pattern.compile(
            "\\bon(?:Press|Click|Submit)\\s*=\\s*\\{\\s*(?:\\(\\s*\\w*\\s*\\)\\s*=>\\s*)?(?:void\\s+)?(?:handleSubmit\\(\\s*)?(\\w+)\\s*(?:\\(\\s*\\w*\\s*\\))?\\s*\\)?\\s*\\}");
    private static final Pattern SUBMIT_WORDS = Pattern.compile(
            "(?i)submit|log ?in|sign ?in|sign ?up|register|save|add|create|send|continue|next|confirm|update|search|pay|book|checkout|post|join|get started|subscribe|reset");
    private static final Pattern NETWORK_CALL = Pattern.compile(
            "\\b(?:fetch|axios|api|apiClient|httpClient|http|request|supabase|firebase|graphql|gql|trpc|\\$http|ky)\\s*[.(]"
            + "|\\b(?:signInWith\\w*|createUserWith\\w*|useMutation|mutate\\w*|mutation)\\b");
    private static final Pattern NETWORK_MODULE = Pattern.compile("(?i)api|service|client|http|request|firebase|supabase|graphql|server|backend");
    private static final Pattern LEAVES_SCREEN = Pattern.compile(
            "(?i)dispatch\\(\\s*\\w*(?:login|signin|setuser|authenticate|setauth|register|signup)\\w*"
            + "|navigation\\.(?:navigate|replace|reset|goBack)|router\\.(?:push|replace)|navigate\\(|setIsAuthenticated|setLoggedIn|setIsLoggedIn|setUser\\(|signIn\\(");
    private static final Pattern REQUIRED_VALIDATION = Pattern.compile(
            "(?i)if\\s*\\(\\s*!\\s*\\w+|\\.trim\\(\\)\\s*(?:===?|!==?)\\s*['\"]{2}|\\.length\\s*(?:===?|<)\\s*\\d|is required|please (?:enter|fill|provide|select)"
            + "|\\brequired\\b|\\.required\\(|\\.min\\(1");
    private static final Pattern EMAIL_VALIDATION = Pattern.compile(
            "(?i)includes\\(\\s*['\"]@['\"]\\s*\\)|valid email|invalid email|isEmail|type=[\"']email[\"']|\\.email\\(|@[^\\n]{0,40}\\\\\\.|\\[\\^\\\\s@\\]|email-address");
    private static final Pattern MIN_LENGTH = Pattern.compile(
            "(?i)password\\w*\\.length\\s*<\\s*(\\d{1,2})|at least (\\d{1,2}) characters|minLength\\s*[=:]\\s*\\{?\\s*(\\d{1,2})|password[^\\n]{0,60}\\.min\\(\\s*(\\d{1,2})");
    private static final Pattern MISMATCH_VALIDATION = Pattern.compile("(?i)do(?: not|n't) match|mismatch|must match|passwords? (?:are )?not (?:the )?same|password\\w*\\s*!==?\\s*confirm\\w*|confirm\\w*\\s*!==?\\s*password");
    private static final Pattern AUTH_GUARD = Pattern.compile("(!?)\\s*\\(?\\s*[\\w.]*?(isAuthenticated|isLoggedIn|loggedIn|isSignedIn|signedIn|userToken|token|session|currentUser|user)\\b\\s*\\)?\\s*\\?");
    private static final Pattern AUTHY_NAME = Pattern.compile("(?i)auth|login|signin|sign_in|welcome|onboard|landing|splash|intro|getstarted|unauth|guest|public");

    // Web routing
    private static final Pattern JSX_ROUTE = Pattern.compile("<Route\\b");
    private static final Pattern OBJECT_ROUTE = Pattern.compile("\\bpath\\s*:\\s*['\"](/?[\\w./~-]*)['\"]");
    private static final Pattern STATIC_PATH = Pattern.compile("^/[\\w./~-]*$");

    // API
    private static final Pattern EX_ROUTE = Pattern.compile(
            "(?m)^\\s*(app|router|server|api|\\w*[Rr]outer|\\w*[Rr]outes)\\.(get|post|put|patch|delete)\\(\\s*['\"`](/[^'\"`]*)['\"`]\\s*,(.*)$");
    private static final Pattern EX_MOUNT = Pattern.compile("(?m)^\\s*(?:app|server)\\.use\\(\\s*['\"`](/[^'\"`]*)['\"`]\\s*,(.*)$");
    private static final Pattern AUTH_MIDDLEWARE = Pattern.compile(
            "(?i)\\b(?:auth\\w*|protect\\w*|verify\\w*|require\\w*|isAuth\\w*|ensure\\w*|authenticate\\w*|passport\\.authenticate|jwt\\w*|checkAuth\\w*|isLoggedIn|isAdmin|guard\\w*|withAuth|clerk\\w*)\\b");
    private static final Pattern SPA_CATCH_ALL = Pattern.compile("\\.(?:get|use)\\(\\s*['\"](?:\\*|/\\*|/\\*splat|\\(\\.\\*\\))['\"]");
    private static final Pattern PY_ROUTE = Pattern.compile(
            "(?m)^\\s*@(\\w+)\\.(get|post|put|patch|delete|route)\\(\\s*['\"]([^'\"]*)['\"]([^\\n]*)\\)\\s*\\R((?:\\s*@[^\\n]+\\R)*)\\s*(?:async\\s+)?def\\s+\\w+\\s*\\((.*?)\\)\\s*(?:->[^:]+)?:",
            Pattern.DOTALL);
    private static final Pattern PY_AUTH = Pattern.compile(
            "get_current_user(?!_optional)|get_current_active\\w*|get_current_superuser|oauth2_scheme|HTTPBearer|Security\\s*\\(|verify_token|require_auth|login_required|jwt_required|auth_required|permission_classes");
    private static final Pattern PY_CONST = Pattern.compile("(?m)^\\s*([A-Z][A-Z0-9_]+)\\s*(?::\\s*[^=\\n]+)?=\\s*['\"](/[^'\"]*)['\"]");
    private static final Pattern PY_FROM_IMPORT = Pattern.compile("(?m)^\\s*from\\s+([.\\w]+)\\s+import\\s+([^\\n#(]+)");
    private static final Pattern PY_INCLUDE = Pattern.compile("\\.(?:include_router|register_blueprint)\\(\\s*([\\w.]+)((?:[^()]|\\([^()]*\\))*)\\)");
    private static final Pattern PY_PREFIX_ARG = Pattern.compile("(?:url_)?prefix\\s*=\\s*(f?['\"][^'\"]*['\"])");
    private static final Pattern PY_ROUTER_DECL = Pattern.compile("\\b(?:APIRouter|Blueprint)\\(((?:[^()]|\\([^()]*\\))*)\\)");
    private static final Pattern SPRING_CLASS_MAPPING = Pattern.compile("@RequestMapping\\s*\\(([^)]*)\\)[\\s\\S]{0,400}?\\bclass\\s");
    private static final Pattern SPRING_METHOD_MAPPING = Pattern.compile("@(Get|Post|Put|Patch|Delete)Mapping\\b(?:\\s*\\(([^)]*)\\))?");
    private static final Pattern NEST_CONTROLLER = Pattern.compile("@Controller\\(\\s*(?:['\"]([^'\"]*)['\"])?\\s*\\)");
    private static final Pattern NEST_METHOD = Pattern.compile("@(Get|Post|Put|Patch|Delete)\\(\\s*(?:['\"]([^'\"]*)['\"])?\\s*\\)");
    private static final Pattern FIRST_STRING = Pattern.compile("\"([^\"]*)\"");
    private static final Pattern JAVA_SECURED = Pattern.compile("@(?:PreAuthorize|Secured|RolesAllowed)\\b|@AuthenticationPrincipal|\\bPrincipal\\s+\\w+|\\bAuthentication\\s+\\w+");

    // ---- Models ---------------------------------------------------------------------------------------------
    record Tag(String name, String attrs, String inner, int start, int end) {}
    record Field(String locator, String kind) {}
    record Clickable(String text, String navTarget, String href, String handler) {}
    record FormInfo(String submitText, List<Field> fields, boolean required, boolean emailCheck, Integer minPassword,
                    boolean mismatchCheck, boolean localOnly, boolean leaves) {}
    record Endpoint(String method, String path, boolean secured, Path source) {}
    record ScreenDef(String name, String component, String navigator, String label, Path navFile) {}

    private static final class Scn {
        final String name;
        final String source;
        final List<String> steps = new ArrayList<>();
        final List<String> expects = new ArrayList<>();
        Scn(String name, Object source) { this.name = name; this.source = source == null ? null : source.toString(); }
        Scn step(String s) { steps.add(s); return this; }
        Scn steps(List<String> s) { steps.addAll(s); return this; }
        Scn expect(String e) { expects.add(e); return this; }
        Scn expects(List<String> e) { expects.addAll(e); return this; }
        String render() {
            StringBuilder b = new StringBuilder("## Scenario: ").append(name).append('\n');
            if (source != null) b.append("- Source: ").append(source).append('\n');
            for (String s : steps) b.append("- ").append(s).append('\n');
            for (String e : expects) b.append("- Expected: ").append(e).append('\n');
            return b.append('\n').toString();
        }
    }

    private Path root;
    private final Map<Path, String> js = new LinkedHashMap<>();
    private final Map<Path, String> py = new LinkedHashMap<>();
    private final Map<Path, String> java = new LinkedHashMap<>();
    private final Map<Path, String> packages = new LinkedHashMap<>();
    private boolean hasRN, hasExpoRouter, hasNext, hasSpa, hasStaticHtml;

    String generate(Path rawRoot, String projectName) throws IOException {
        root = rawRoot.toAbsolutePath().normalize();
        collect();

        Map<String, List<Scn>> features = new LinkedHashMap<>();
        boolean hasUi = hasRN || hasNext || hasSpa || hasStaticHtml;
        if (hasUi) features.put(projectName + " Smoke & Responsive", smokeScenarios());

        Map<String, Path> routes = hasUi ? webRoutes() : Map.of();
        List<Scn> pages = new ArrayList<>();
        List<Scn> links = new ArrayList<>();
        List<Scn> forms = new ArrayList<>();
        if (!routes.isEmpty()) pageScenarios(routes, pages, links, forms);

        List<Scn> flows = new ArrayList<>();
        if (hasRN && !hasExpoRouter) nativeScreenScenarios(flows, forms);

        if (!pages.isEmpty()) features.put(projectName + " Page Coverage", pages);
        if (!links.isEmpty()) features.put(projectName + " Navigation", links);
        if (!flows.isEmpty()) features.put(projectName + " Screen Flows", flows);
        if (!forms.isEmpty()) features.put(projectName + " Forms & Input Validation", forms);

        List<Scn> api = apiScenarios();
        if (!api.isEmpty()) features.put(projectName + " API Robustness & Security", api);

        StringBuilder out = new StringBuilder();
        for (var feature : features.entrySet()) {
            if (feature.getValue().isEmpty()) continue;
            out.append("# Feature: ").append(feature.getKey()).append("\n\n");
            Set<String> names = new HashSet<>();
            for (Scn scn : feature.getValue()) {
                if (names.add(scn.name)) out.append(scn.render());
            }
        }
        return out.toString();
    }

    // ---- Source collection ----------------------------------------------------------------------------------
    private void collect() throws IOException {
        boolean hasMainBackend = Files.isDirectory(root.resolve("backend")) || Files.isDirectory(root.resolve("server"))
                || Files.isDirectory(root.resolve("api"));
        try (var walk = RepositoryAnalyzer.walkSkipping(root, 12, SKIP)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                if (Files.size(file) > MAX_SOURCE_BYTES) continue;
                Path norm = file.toAbsolutePath().normalize();
                Path rel = root.relativize(norm);
                if (hasMainBackend && rel.getNameCount() > 1) {
                    String top = rel.getName(0).toString().toLowerCase(Locale.ROOT);
                    if (top.matches("(?:demo|sample|example)[-_].*") || top.contains("vulnerable")) continue;
                }
                String name = norm.getFileName().toString();
                if (name.equals("package.json")) {
                    packages.put(norm, Files.readString(norm));
                } else if (name.matches(".*\\.(?:jsx?|tsx?|mjs|cjs)") && !name.matches(".*\\.(?:test|spec|stories|min|bundle|chunk|d|config)\\..*")) {
                    js.put(norm, Files.readString(norm));
                } else if (name.endsWith(".py") && !name.startsWith("test_") && !name.endsWith("_test.py") && !name.equals("conftest.py")) {
                    py.put(norm, Files.readString(norm));
                } else if (name.endsWith(".java") && !name.matches(".*(?:Test|Tests|IT)\\.java$")) {
                    java.put(norm, Files.readString(norm));
                } else if (name.equals("index.html") && norm.getParent().equals(root) && !Files.exists(root.resolve("package.json"))) {
                    hasStaticHtml = true;
                }
            }
        }
        for (String pkg : packages.values()) {
            if (pkg.contains("\"expo\"") || pkg.contains("\"react-native\"")) {
                hasRN = true;
                if (pkg.contains("\"expo-router\"")) hasExpoRouter = true;
            } else if (pkg.contains("\"next\"")) {
                hasNext = true;
            } else if (pkg.matches("(?s).*\"(?:vite|react-scripts|@angular/core|vue|svelte|react-dom|preact|solid-js|@remix-run/react|gatsby)\".*")) {
                hasSpa = true;
            }
        }
    }

    // ---- Smoke ----------------------------------------------------------------------------------------------
    private List<Scn> smokeScenarios() {
        List<Scn> list = new ArrayList<>();
        list.add(new Scn("Home page loads and renders content", null)
                .step("Open /").expect("page renders content").expect("no uncaught page errors"));
        list.add(new Scn("Home page sets a document title", null).step("Open /").expect("page has title"));
        list.add(new Scn("Home page fits a mobile viewport 375x667 without horizontal scroll", null)
                .step("Resize viewport to 375x667").step("Open /").expect("page renders content").expect("no horizontal scroll"));
        list.add(new Scn("Home page fits a tablet viewport 768x1024 without horizontal scroll", null)
                .step("Resize viewport to 768x1024").step("Open /").expect("page renders content").expect("no horizontal scroll"));
        list.add(new Scn("Home page renders on a large desktop viewport 1920x1080", null)
                .step("Resize viewport to 1920x1080").step("Open /").expect("page renders content").expect("no uncaught page errors"));
        if (!hasRN) {
            list.add(new Scn("Images on the home page have alt text (accessibility)", null).step("Open /").expect("images have alt text"));
        }
        if (hasRN || hasSpa) {
            list.add(new Scn("Unknown page URL is handled without crashing (invalid route)", null)
                    .step("Open /autoqa-missing-page-404").expect("page renders content").expect("no uncaught page errors"));
        }
        return list;
    }

    // ---- Web routes -----------------------------------------------------------------------------------------
    private Map<String, Path> webRoutes() {
        Map<String, Path> routes = new TreeMap<>();
        for (var entry : js.entrySet()) {
            Path file = entry.getKey();
            String code = entry.getValue();
            String rel = root.relativize(file).toString().replace('\\', '/');

            // Next.js app router / pages router and Expo Router file routes
            String fileRoute = fileBasedRoute(rel, file);
            if (fileRoute != null) {
                routes.putIfAbsent(fileRoute, file);
                continue;
            }
            // React Router JSX <Route path="/x" element={<X />} />
            if (code.contains("<Route")) {
                for (Tag tag : findTags(code, JSX_ROUTE)) {
                    String path = attr(tag.attrs(), "path");
                    if (path == null || !STATIC_PATH.matcher(path).matches()) continue;
                    Matcher el = Pattern.compile("(?:element=\\{\\s*<|component=\\{\\s*)(\\w+)").matcher(tag.attrs());
                    Path component = el.find() ? resolveComponent(file, code, el.group(1)) : null;
                    routes.putIfAbsent(path, component);
                }
            }
            // Object routes: createBrowserRouter / vue-router / angular
            if (code.matches("(?s).*(?:createBrowserRouter|createHashRouter|createRouter|RouterModule|Routes\\s*=|routes\\s*[:=]|useRoutes).*")) {
                Matcher m = OBJECT_ROUTE.matcher(code);
                while (m.find()) {
                    String path = m.group(1).startsWith("/") ? m.group(1) : "/" + m.group(1);
                    if (!STATIC_PATH.matcher(path).matches() || path.contains("**")) continue;
                    String window = code.substring(m.end(), Math.min(code.length(), m.end() + 250));
                    Matcher el = Pattern.compile("(?:element\\s*:\\s*<|component\\s*:\\s*)(\\w+)").matcher(window);
                    Path component = el.find() ? resolveComponent(file, code, el.group(1)) : null;
                    routes.putIfAbsent(path.replaceAll("/{2,}", "/"), component);
                }
            }
        }
        if (!routes.containsKey("/")) {
            for (String candidate : List.of("src/App.tsx", "src/App.jsx", "src/App.js", "App.tsx", "App.jsx", "App.js",
                    "frontend/src/App.tsx", "frontend/src/App.jsx", "client/src/App.tsx", "client/src/App.jsx")) {
                Path p = root.resolve(candidate).normalize();
                if (js.containsKey(p) && !js.get(p).contains("<Route") && !js.get(p).contains("NavigationContainer")) {
                    routes.put("/", p);
                    break;
                }
            }
        }
        if (routes.size() > MAX_PAGES) {
            Map<String, Path> trimmed = new TreeMap<>();
            routes.entrySet().stream().limit(MAX_PAGES).forEach(e -> trimmed.put(e.getKey(), e.getValue()));
            return trimmed;
        }
        return routes;
    }

    private String fileBasedRoute(String rel, Path file) {
        String[] parts = rel.split("/");
        String fileName = parts[parts.length - 1];
        for (int i = 0; i < parts.length - 1; i++) {
            boolean appDir = parts[i].equals("app");
            boolean pagesDir = parts[i].equals("pages");
            if (!appDir && !pagesDir) continue;
            Path dir = root.resolve(String.join("/", Arrays.copyOfRange(parts, 0, i)));
            Path pkgDir = Files.exists(dir.resolve("package.json")) ? dir
                    : (dir.getFileName() != null && dir.getFileName().toString().equals("src") ? dir.getParent() : null);
            if (pkgDir == null) continue;
            String pkg = packages.getOrDefault(pkgDir.resolve("package.json").normalize(), "");
            boolean next = pkg.contains("\"next\"") || Files.exists(pkgDir.resolve("next.config.js"))
                    || Files.exists(pkgDir.resolve("next.config.mjs")) || Files.exists(pkgDir.resolve("next.config.ts"));
            boolean expoRouter = pkg.contains("\"expo-router\"");
            List<String> segs = new ArrayList<>(Arrays.asList(parts).subList(i + 1, parts.length - 1));
            if (next && appDir) {
                if (!fileName.matches("page\\.(?:jsx?|tsx?)")) return null;
            } else if ((next && pagesDir) || (expoRouter && appDir)) {
                String stem = fileName.replaceFirst("\\.(?:jsx?|tsx?)$", "");
                if (stem.startsWith("_") || stem.startsWith("+") || stem.equals("404") || stem.equals("500")) return null;
                if (next && pagesDir && !segs.isEmpty() && segs.get(0).equals("api")) return null;
                if (!stem.equals("index")) segs.add(stem);
            } else {
                continue;
            }
            List<String> clean = new ArrayList<>();
            for (String seg : segs) {
                if (seg.startsWith("(") && seg.endsWith(")")) continue;
                if (seg.startsWith("[") || seg.startsWith("@") || seg.startsWith("_")) return null;
                clean.add(seg);
            }
            return "/" + String.join("/", clean);
        }
        return null;
    }

    private void pageScenarios(Map<String, Path> routes, List<Scn> pages, List<Scn> links, List<Scn> forms) {
        int mobile = 0;
        for (var route : routes.entrySet()) {
            String path = route.getKey();
            Path src = route.getValue() == null ? null : root.relativize(route.getValue());
            if (!path.equals("/")) {
                pages.add(new Scn("Page " + path + " loads and renders content", src)
                        .step("Open " + path).expect("page renders content").expect("no uncaught page errors"));
                if (mobile++ < 5) {
                    pages.add(new Scn("Page " + path + " fits a mobile viewport without horizontal scroll", src)
                            .step("Resize viewport to 375x667").step("Open " + path).expect("page renders content").expect("no horizontal scroll"));
                }
            }
        }
        // Link navigation and forms, from each route's component (and the components it renders directly)
        for (var route : routes.entrySet()) {
            if (route.getValue() == null) continue;
            String path = route.getKey();
            for (Path file : withDirectImports(route.getValue())) {
                String code = clean(js.get(file));
                for (Clickable c : clickables(code)) {
                    if (links.size() >= MAX_LINKS) break;
                    if (c.href() == null || c.text() == null || c.href().equals(path) || !routes.containsKey(c.href())) continue;
                    links.add(new Scn("Clicking '" + c.text() + "' on " + path + " navigates to " + c.href(), root.relativize(file))
                            .step("Open " + path).step("Click \"" + c.text() + "\"")
                            .expect("page path: " + c.href()).expect("no uncaught page errors"));
                }
                if (forms.size() / 4 < MAX_FORMS) {
                    FormInfo form = detectForm(file, code);
                    if (form != null) {
                        String label = labelFor(path, form);
                        addFormScenarios(forms, label, List.of("Open " + path), List.of("page path: " + path), null, form, root.relativize(file));
                        break;
                    }
                }
            }
        }
    }

    private String labelFor(String path, FormInfo form) {
        String p = path.equals("/") ? "home" : path;
        return "'" + form.submitText() + "' form on " + p;
    }

    // ---- React Native screens -------------------------------------------------------------------------------
    private void nativeScreenScenarios(List<Scn> flows, List<Scn> forms) {
        Map<String, ScreenDef> screens = new LinkedHashMap<>();
        Map<String, List<ScreenDef>> byNavigator = new LinkedHashMap<>();
        Path containerFile = null;
        for (var entry : js.entrySet()) {
            String code = clean(entry.getValue());
            if (code.contains("NavigationContainer") && containerFile == null && code.contains("<NavigationContainer")) containerFile = entry.getKey();
            if (!code.contains(".Screen")) continue;
            for (Tag tag : findTags(code, Pattern.compile("<(\\w+)\\.Screen\\b"))) {
                String nav = tag.name();
                String name = attr(tag.attrs(), "name");
                Matcher comp = Pattern.compile("component\\s*=\\s*\\{\\s*(\\w+)\\s*\\}").matcher(tag.attrs());
                if (name == null || !comp.find()) continue;
                Matcher lbl = Pattern.compile("(?:tabBarLabel|title)\\s*:\\s*['\"]([^'\"]+)['\"]").matcher(tag.attrs());
                ScreenDef def = new ScreenDef(name, comp.group(1), nav, lbl.find() ? lbl.group(1) : name, entry.getKey());
                screens.putIfAbsent(name, def);
                byNavigator.computeIfAbsent(nav, k -> new ArrayList<>()).add(def);
            }
        }

        // Screen definitions: component -> source file, plus visible copy
        Map<String, Path> screenFiles = new LinkedHashMap<>();
        for (ScreenDef def : screens.values()) {
            Path f = resolveComponent(def.navFile(), js.get(def.navFile()), def.component());
            if (f != null && !f.equals(def.navFile())) screenFiles.put(def.name(), f);
        }

        String initialName = null;
        String postAuthName = null;
        if (!screens.isEmpty()) {
            List<ScreenDef> rootScreens = rootNavigatorScreens(containerFile, byNavigator);
            String containerCode = containerFile == null ? "" : clean(js.get(containerFile));
            boolean guarded = AUTH_GUARD.matcher(containerCode).find() && rootScreens.size() > 1;
            ScreenDef first = rootScreens.isEmpty() ? null : rootScreens.get(0);
            if (guarded) {
                ScreenDef authy = rootScreens.stream().filter(s -> AUTHY_NAME.matcher(s.name() + s.component()).find()).findFirst().orElse(null);
                if (authy != null) {
                    first = authy;
                    postAuthName = rootScreens.stream().filter(s -> s != authy).map(ScreenDef::name).findFirst().orElse(null);
                }
            }
            if (first != null) initialName = leafScreen(first, byNavigator, screenFiles, 0);
        } else {
            // Single-screen React Native app: App component is the only screen
            for (String c : List.of("App.tsx", "App.jsx", "App.js", "src/App.tsx", "src/App.jsx", "src/App.js")) {
                Path p = root.resolve(c).normalize();
                if (js.containsKey(p)) {
                    screenFiles.put("App", p);
                    initialName = "App";
                    break;
                }
            }
        }
        if (initialName == null || !screenFiles.containsKey(initialName)) return;

        Map<String, List<String>> texts = new LinkedHashMap<>();
        for (var e : screenFiles.entrySet()) texts.put(e.getKey(), visibleTexts(clean(js.get(e.getValue()))));
        Map<String, String> markers = new LinkedHashMap<>();
        for (String name : screenFiles.keySet()) {
            String marker = uniqueMarker(name, screenFiles, texts, screens);
            if (marker != null) markers.put(name, marker);
        }

        Path initialFile = screenFiles.get(initialName);
        String initialCode = clean(js.get(initialFile));
        String initialMarker = markers.get(initialName);
        String initialLabel = humanize(initialName);
        if (initialMarker != null) {
            flows.add(new Scn("App launches on the " + initialLabel + " screen", root.relativize(initialFile))
                    .step("Open /").expect("visible text: " + initialMarker).expect("no uncaught page errors"));
        }

        // One-hop navigation from the initial screen
        for (Clickable c : clickables(initialCode)) {
            if (c.navTarget() == null || c.text() == null) continue;
            String target = screens.containsKey(c.navTarget()) ? leafScreen(screens.get(c.navTarget()), byNavigator, screenFiles, 0) : null;
            if (target == null || !markers.containsKey(target) || target.equals(initialName)) continue;
            Path targetFile = screenFiles.get(target);
            List<String> prefix = List.of("Open /", "Click \"" + c.text() + "\"", "Verify text \"" + markers.get(target) + "\"");
            flows.add(new Scn("Tapping '" + c.text() + "' on " + initialLabel + " opens the " + humanize(target) + " screen", root.relativize(initialFile))
                    .step("Open /").step("Click \"" + c.text() + "\"")
                    .expect("visible text: " + markers.get(target)).expect("no uncaught page errors"));
            FormInfo form = detectForm(targetFile, clean(js.get(targetFile)));
            if (form != null) {
                addFormScenarios(forms, "'" + form.submitText() + "' form on " + humanize(target) + " screen", prefix,
                        List.of("visible text: " + markers.get(target)), markers.get(target), form, root.relativize(targetFile));
            }
        }

        // Forms on the initial screen, and post-login navigation when the login works without a backend
        FormInfo initialForm = detectForm(initialFile, initialCode);
        if (initialForm != null) {
            List<String> stay = initialMarker != null ? List.of("visible text: " + initialMarker) : List.of("page renders content");
            addFormScenarios(forms, "'" + initialForm.submitText() + "' form on " + initialLabel + " screen", List.of("Open /"),
                    stay, initialMarker, initialForm, root.relativize(initialFile));

            if (postAuthName != null && initialForm.localOnly() && initialForm.leaves() && screens.containsKey(postAuthName)) {
                ScreenDef post = screens.get(postAuthName);
                String home = leafScreen(post, byNavigator, screenFiles, 0);
                List<ScreenDef> tabs = byNavigator.getOrDefault(navigatorOf(post, byNavigator), List.of());
                if (home != null && markers.containsKey(home)) {
                    List<String> login = new ArrayList<>(List.of("Open /"));
                    for (Field f : initialForm.fields()) login.add(fill(validValue(f.kind()), f.locator()));
                    login.add("Click \"" + initialForm.submitText() + "\"");
                    flows.add(new Scn("Signing in through " + initialLabel + " lands on the " + humanize(home) + " screen", root.relativize(initialFile))
                            .steps(login).expect("visible text: " + markers.get(home)).expect("no uncaught page errors"));
                    List<String> loggedIn = new ArrayList<>(login);
                    loggedIn.add("Verify text \"" + markers.get(home) + "\"");
                    for (ScreenDef tab : tabs) {
                        String leaf = leafScreen(tab, byNavigator, screenFiles, 0);
                        if (leaf == null || leaf.equals(home) || !markers.containsKey(leaf)) continue;
                        flows.add(new Scn("Signed-in user can open the " + tab.label() + " tab", root.relativize(screenFiles.get(leaf)))
                                .steps(loggedIn).step("Click \"" + tab.label() + "\"")
                                .expect("visible text: " + markers.get(leaf)).expect("no uncaught page errors"));
                    }
                }
            }
        }
    }

    private List<ScreenDef> rootNavigatorScreens(Path containerFile, Map<String, List<ScreenDef>> byNavigator) {
        if (containerFile != null) {
            String code = clean(js.get(containerFile));
            int at = code.indexOf("<NavigationContainer");
            Matcher nav = Pattern.compile("<(\\w+)\\.Navigator\\b").matcher(code);
            if (at >= 0 && nav.find(at) && byNavigator.containsKey(nav.group(1))) return byNavigator.get(nav.group(1));
            Matcher child = Pattern.compile("<([A-Z]\\w+)\\s*/>").matcher(code);
            if (at >= 0 && child.find(at)) {
                String ident = child.group(1);
                for (var e : byNavigator.entrySet()) {
                    if (e.getValue().stream().anyMatch(s -> s.navFile() != null && clean(js.get(s.navFile())).matches("(?s).*(?:function|const)\\s+" + ident + "\\b.*"))) {
                        // navigator rendered by that component: first navigator declared in its body
                        String body = componentBody(clean(js.get(e.getValue().get(0).navFile())), ident);
                        if (body != null) {
                            Matcher inner = Pattern.compile("<(\\w+)\\.Navigator\\b").matcher(body);
                            if (inner.find() && byNavigator.containsKey(inner.group(1))) return byNavigator.get(inner.group(1));
                        }
                    }
                }
            }
        }
        return byNavigator.isEmpty() ? List.of() : byNavigator.values().iterator().next();
    }

    /** Resolves a screen that is itself a nested navigator down to the first concrete screen it shows. */
    private String leafScreen(ScreenDef def, Map<String, List<ScreenDef>> byNavigator, Map<String, Path> screenFiles, int depth) {
        if (depth > 5) return null;
        if (screenFiles.containsKey(def.name())) return def.name();
        String navCode = clean(js.get(def.navFile()));
        String body = componentBody(navCode, def.component());
        if (body == null) return null;
        Matcher nav = Pattern.compile("<(\\w+)\\.Navigator\\b([^>]*)").matcher(body);
        if (!nav.find() || !byNavigator.containsKey(nav.group(1))) return null;
        List<ScreenDef> children = byNavigator.get(nav.group(1));
        String initial = attr(nav.group(2), "initialRouteName");
        ScreenDef first = children.stream().filter(s -> s.name().equals(initial)).findFirst().orElse(children.get(0));
        return leafScreen(first, byNavigator, screenFiles, depth + 1);
    }

    private String navigatorOf(ScreenDef def, Map<String, List<ScreenDef>> byNavigator) {
        String body = componentBody(clean(js.get(def.navFile())), def.component());
        if (body == null) return null;
        Matcher nav = Pattern.compile("<(\\w+)\\.Navigator\\b").matcher(body);
        return nav.find() ? nav.group(1) : null;
    }

    private String uniqueMarker(String name, Map<String, Path> files, Map<String, List<String>> texts, Map<String, ScreenDef> screens) {
        List<String> own = texts.getOrDefault(name, List.of());
        Set<String> labels = new HashSet<>();
        for (ScreenDef s : screens.values()) { labels.add(s.label().toLowerCase(Locale.ROOT)); labels.add(s.name().toLowerCase(Locale.ROOT)); }
        String fallback = null;
        for (String text : own) {
            String lower = text.toLowerCase(Locale.ROOT);
            if (text.length() < 4 || labels.contains(lower)) continue;
            boolean shared = false;
            for (var other : texts.entrySet()) {
                if (other.getKey().equals(name)) continue;
                for (String t : other.getValue()) {
                    if (t.toLowerCase(Locale.ROOT).contains(lower) || lower.contains(t.toLowerCase(Locale.ROOT)) && t.length() >= 4) { shared = true; break; }
                }
                if (shared) break;
            }
            if (!shared) {
                if (text.contains(" ")) return text;
                if (fallback == null) fallback = text;
            }
        }
        return fallback;
    }

    // ---- Forms ----------------------------------------------------------------------------------------------
    private FormInfo detectForm(Path file, String code) {
        if (code == null) return null;
        List<Field> fields = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Tag input : findTags(code, INPUT_TAG)) {
            String a = input.attrs();
            String type = Optional.ofNullable(attr(a, "type")).orElse("").toLowerCase(Locale.ROOT);
            if (type.matches("hidden|checkbox|radio|submit|button|file|range|color|reset|image")) continue;
            if (a.contains("editable={false}") || a.contains("disabled={true}")) continue;
            String locator = firstNonNull(attr(a, "placeholder"), attr(a, "name"), attr(a, "id"), attr(a, "aria-label"), attr(a, "label"), attr(a, "accessibilityLabel"));
            if (locator == null || locator.length() > 60 || !seen.add(locator)) continue;
            String hint = (locator + " " + type + " " + Optional.ofNullable(attr(a, "keyboardType")).orElse("")
                    + (a.contains("secureTextEntry") ? " password" : "") + " " + Optional.ofNullable(attr(a, "autoComplete")).orElse("")).toLowerCase(Locale.ROOT);
            fields.add(new Field(locator, kindOf(hint)));
            if (fields.size() >= 8) break;
        }
        if (fields.isEmpty()) return null;

        // Submit control: explicit submit button, else a handler-backed control with submit-like wording
        String submit = null;
        String handler = null;
        for (Tag t : findTags(code, CLICKABLE_TAG)) {
            String type = attr(t.attrs(), "type");
            if ("submit".equalsIgnoreCase(type)) {
                submit = controlText(t);
                if (submit != null) break;
            }
        }
        for (Tag t : findTags(code, Pattern.compile("<(input)\\b"))) {
            if ("submit".equalsIgnoreCase(attr(t.attrs(), "type")) && attr(t.attrs(), "value") != null && submit == null) submit = attr(t.attrs(), "value");
        }
        Matcher formTag = FORM_TAG.matcher(code);
        if (formTag.find()) {
            List<Tag> f = findTags(code.substring(formTag.start()), FORM_TAG);
            if (!f.isEmpty()) {
                Matcher h = ON_PRESS_HANDLER.matcher(f.get(0).attrs());
                if (h.find()) handler = h.group(1);
            }
        }
        if (submit == null) {
            Clickable best = null;
            for (Clickable c : clickables(code)) {
                if (c.handler() == null || c.text() == null || c.navTarget() != null || c.href() != null) continue;
                if (best == null) best = c;
                if (SUBMIT_WORDS.matcher(c.text() + " " + c.handler()).find()) { best = c; break; }
            }
            if (best == null) return null;
            submit = best.text();
            if (handler == null) handler = best.handler();
        } else if (handler == null) {
            for (Clickable c : clickables(code)) {
                if (submit.equals(c.text()) && c.handler() != null) { handler = c.handler(); break; }
            }
        }
        if (submit == null || submit.isBlank()) return null;

        String body = handler == null ? null : functionBody(code, handler);
        String scope = body != null ? body : code;
        boolean required = REQUIRED_VALIDATION.matcher(scope).find() || code.matches("(?s).*<input\\b[^>]*\\brequired\\b.*");
        boolean email = fields.stream().anyMatch(f -> f.kind().equals("email")) && EMAIL_VALIDATION.matcher(code).find();
        Integer min = null;
        Matcher ml = MIN_LENGTH.matcher(code);
        if (ml.find()) {
            for (int g = 1; g <= ml.groupCount(); g++) if (ml.group(g) != null) { min = Integer.parseInt(ml.group(g)); break; }
        }
        boolean mismatch = fields.stream().filter(f -> f.kind().equals("password")).count() >= 2 && MISMATCH_VALIDATION.matcher(code).find();
        boolean local = body != null && !NETWORK_CALL.matcher(body).find() && !callsNetworkModule(file, code, body);
        boolean leaves = body != null && LEAVES_SCREEN.matcher(body).find();
        return new FormInfo(submit, fields, required, email, min != null && min > 1 && min < 40 ? min : null, mismatch, local, leaves);
    }

    private boolean callsNetworkModule(Path file, String code, String body) {
        Matcher imports = IMPORT_NAMED.matcher(code);
        while (imports.find()) {
            if (!NETWORK_MODULE.matcher(imports.group(2)).find()) continue;
            for (String name : imports.group(1).split(",")) {
                String local = name.trim().replaceFirst("^.*\\s+as\\s+", "").trim();
                if (!local.isEmpty() && Pattern.compile("\\b" + Pattern.quote(local) + "\\s*\\(").matcher(body).find()) return true;
            }
        }
        Matcher defaults = IMPORT_DEFAULT.matcher(code);
        while (defaults.find()) {
            String name = defaults.group(1) != null ? defaults.group(1) : defaults.group(3);
            String module = defaults.group(2) != null ? defaults.group(2) : defaults.group(4);
            if (name != null && NETWORK_MODULE.matcher(module).find()
                    && Pattern.compile("\\b" + Pattern.quote(name) + "\\s*[.(]").matcher(body).find()) return true;
        }
        return false;
    }

    private void addFormScenarios(List<Scn> out, String label, List<String> prefix, List<String> stay, String marker, FormInfo form, Path source) {
        String click = "Click \"" + form.submitText() + "\"";
        Field email = form.fields().stream().filter(f -> f.kind().equals("email")).findFirst().orElse(null);
        List<Field> passwords = form.fields().stream().filter(f -> f.kind().equals("password")).toList();

        if (form.required()) {
            out.add(new Scn("Empty " + label + " is rejected (invalid input)", source)
                    .steps(prefix).step(click).expects(stay).expect("no uncaught page errors"));
        }
        if (form.emailCheck() && email != null) {
            Scn s = new Scn(capitalize(label) + " rejects an invalid email address", source).steps(prefix);
            for (Field f : form.fields()) s.step(fill(f == email ? "autoqa-invalid-email" : validValue(f.kind()), f.locator()));
            out.add(s.step(click).expects(stay));
        }
        if (form.minPassword() != null && !passwords.isEmpty()) {
            String shortPass = "Aa1#Bb2$Cc3%Dd4^Ee5&".substring(0, form.minPassword() - 1);
            Scn s = new Scn("Boundary: " + label + " rejects a password shorter than " + form.minPassword() + " characters", source).steps(prefix);
            for (Field f : form.fields()) s.step(fill(f.kind().equals("password") ? shortPass : validValue(f.kind()), f.locator()));
            out.add(s.step(click).expects(stay));
        }
        if (form.mismatchCheck() && passwords.size() >= 2) {
            Scn s = new Scn(capitalize(label) + " rejects mismatched password confirmation (invalid input)", source).steps(prefix);
            for (Field f : form.fields()) {
                String v = f == passwords.get(1) ? "AutoQA#Different9" : validValue(f.kind());
                s.step(fill(v, f.locator()));
            }
            out.add(s.step(click).expects(stay));
        }
        Scn longInput = new Scn("Boundary: " + label + " handles 300-character input without crashing", source).steps(prefix);
        for (Field f : form.fields()) longInput.step(fill(LONG_INPUT, f.locator()));
        out.add(longInput.step(click).expect("page renders content").expect("no uncaught page errors"));

        Scn xss = new Scn("Script injection in " + label + " is not executed (XSS)", source).steps(prefix);
        for (Field f : form.fields()) xss.step(fill(f.kind().equals("password") ? VALID_PASSWORD : INJECTION, f.locator()));
        out.add(xss.step(click).expect("no script injection dialog").expect("no uncaught page errors").expect("page renders content"));

        if (form.localOnly()) {
            Scn ok = new Scn("Valid " + label + " submission succeeds", source).steps(prefix);
            for (Field f : form.fields()) ok.step(fill(validValue(f.kind()), f.locator()));
            ok.step(click).expect("no uncaught page errors");
            if (form.leaves() && marker != null) ok.expect("hidden text: " + marker);
            else ok.expect("page renders content");
            out.add(ok);
        }
    }

    private static String fill(String value, String locator) {
        return "Fill \"" + value + "\" into \"" + locator + "\"";
    }

    static String validValue(String kind) {
        return switch (kind) {
            case "email" -> VALID_EMAIL;
            case "password" -> VALID_PASSWORD;
            case "phone" -> "9876543210";
            case "number" -> "100";
            case "url" -> "https://example.com";
            case "search" -> "test";
            case "name" -> "AutoQA Tester";
            case "date" -> "2025-01-15";
            default -> "AutoQA test input";
        };
    }

    static String kindOf(String hint) {
        if (hint.contains("email") || hint.contains("e-mail")) return "email";
        if (hint.contains("password") || hint.contains("passcode") || hint.matches(".*\\bpin\\b.*")) return "password";
        if (hint.matches(".*\\b(?:phone|mobile|tel|phone-pad|contact number)\\b.*")) return "phone";
        if (hint.matches(".*\\b(?:amount|price|number|qty|quantity|age|count|cost|total|numeric|number-pad|decimal-pad)\\b.*")) return "number";
        if (hint.matches(".*\\b(?:url|website|link)\\b.*")) return "url";
        if (hint.contains("search")) return "search";
        if (hint.matches(".*\\b(?:date|dob|birthday)\\b.*")) return "date";
        if (hint.matches(".*\\b(?:name|username|full name|first|last)\\b.*")) return "name";
        return "text";
    }

    // ---- Clickables & visible copy --------------------------------------------------------------------------
    private List<Clickable> clickables(String code) {
        List<Clickable> list = new ArrayList<>();
        for (Tag t : findTags(code, CLICKABLE_TAG)) {
            String text = controlText(t);
            String a = t.attrs();
            Matcher nav = NAVIGATE_CALL.matcher(a);
            String href = firstNonNull(attr(a, "to"), attr(a, "href"));
            if (href != null && !STATIC_PATH.matcher(href).matches()) href = null;
            Matcher h = ON_PRESS_HANDLER.matcher(a);
            String handler = h.find() ? h.group(1) : null;
            if (handler != null && handler.matches("navigation|navigate|router|setTimeout|console|alert|Alert")) handler = null;
            list.add(new Clickable(text, nav.find() ? nav.group(1) : null, href, handler));
        }
        return list;
    }

    private String controlText(Tag t) {
        String label = firstNonNull(attr(t.attrs(), "title"), attr(t.attrs(), "label"), attr(t.attrs(), "text"));
        if (label != null && HUMAN_TEXT.matcher(label.trim()).matches()) return label.trim();
        String direct = literalContent(t.inner());
        if (direct != null) return direct;
        List<String> inner = visibleTexts(t.inner());
        return inner.isEmpty() ? null : inner.get(0);
    }

    /** Literal UI copy in source order: JSX text nodes, ternary defaults ({loading ? 'Saving' : 'Save'}) and braced literals. */
    static List<String> visibleTexts(String code) {
        if (code == null) return List.of();
        List<String> values = new ArrayList<>();
        // Title-like copy first: <Text style={styles.title}>, <h1>, <h2>
        List<String> titled = new ArrayList<>();
        for (Tag t : findTags(code, TEXT_TAG)) {
            String txt = literalContent(t.inner());
            if (txt == null) continue;
            boolean title = t.name().matches("h1|h2|Title|Heading") || t.attrs().matches("(?s).*(?:title|header|heading|brand|appName|hero)\\w*.*");
            if (title) titled.add(txt);
        }
        Matcher m = Pattern.compile(">([^<>{}]+)<|>\\s*(\\{[^{}]*\\})\\s*<").matcher(code);
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : null;
            String txt = raw != null ? normalize(raw) : literalContent(m.group(2));
            if (txt == null || !HUMAN_TEXT.matcher(txt).matches() || txt.matches(".*(?:&&|\\|\\||=|;|\\bconst\\b|\\breturn\\b).*")) continue;
            values.add(txt);
        }
        LinkedHashSet<String> ordered = new LinkedHashSet<>(titled);
        ordered.addAll(values);
        ordered.removeIf(s -> s.length() < 3);
        return new ArrayList<>(ordered);
    }

    private static String literalContent(String inner) {
        if (inner == null) return null;
        String t = inner.trim();
        if (t.isEmpty()) return null;
        Matcher ternary = TERNARY_LITERAL.matcher(t);
        if (ternary.matches()) return normalize(ternary.group(4));
        Matcher braced = BRACED_LITERAL.matcher(t);
        if (braced.matches()) return normalize(braced.group(2));
        if (t.contains("<") || t.contains("{")) {
            // Nested element: first literal text node inside
            Matcher nested = Pattern.compile(">([^<>{}]+)<").matcher(t);
            while (nested.find()) {
                String v = normalize(nested.group(1));
                if (v != null && HUMAN_TEXT.matcher(v).matches()) return v;
            }
            Matcher tern = Pattern.compile("\\{\\s*[\\w.!?()\\s]+\\?\\s*(['\"`])[^'\"`]*\\1\\s*:\\s*(['\"`])([^'\"`{}$]+)\\2\\s*\\}").matcher(t);
            if (tern.find()) return normalize(tern.group(3));
            return null;
        }
        String v = normalize(t);
        return v != null && HUMAN_TEXT.matcher(v).matches() ? v : null;
    }

    private static String normalize(String raw) {
        if (raw == null) return null;
        String v = raw.replace("&apos;", "'").replace("&nbsp;", " ").replace("&amp;", "&").replaceAll("\\s+", " ").trim();
        if (v.matches(".*&[#\\w]+;.*")) return null;
        return v.isEmpty() ? null : v;
    }

    // ---- API ------------------------------------------------------------------------------------------------
    private List<Scn> apiScenarios() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.addAll(expressEndpoints());
        endpoints.addAll(pythonEndpoints());
        endpoints.addAll(springEndpoints());
        endpoints.addAll(nestEndpoints());
        Map<String, Endpoint> unique = new LinkedHashMap<>();
        for (Endpoint e : endpoints) {
            if (!STATIC_PATH.matcher(e.path()).matches()) continue;
            unique.putIfAbsent(e.method() + " " + e.path(), e);
        }
        if (unique.isEmpty()) return List.of();

        List<Scn> list = new ArrayList<>();
        long apiCount = unique.values().stream().filter(e -> e.path().startsWith("/api")).count();
        String prefix = apiCount * 2 >= unique.size() ? "/api" : "";
        boolean catchAll = js.values().stream().anyMatch(c -> SPA_CATCH_ALL.matcher(c).find());
        if (!catchAll) {
            list.add(new Scn("Unknown API endpoint returns a 4xx client error (invalid route)", null)
                    .step("Send GET " + prefix + "/autoqa-nonexistent-endpoint").expect("status >= 400").expect("status < 500"));
        }
        for (Endpoint e : unique.values()) {
            if (list.size() >= MAX_API) break;
            Path src = root.relativize(e.source());
            if (e.secured()) {
                list.add(new Scn("Unauthenticated " + e.method() + " " + e.path() + " is rejected (auth required)", src)
                        .step("Send " + e.method() + " " + e.path()).expect("status >= 400").expect("status < 500"));
            } else if (e.method().matches("POST|PUT|PATCH")) {
                list.add(new Scn("Invalid empty payload to " + e.method() + " " + e.path() + " does not cause a server error", src)
                        .step("Send " + e.method() + " " + e.path()).expect("status < 500"));
            }
        }
        return list.size() == 1 && catchAll ? List.of() : list;
    }

    private List<Endpoint> expressEndpoints() {
        List<Endpoint> out = new ArrayList<>();
        Map<Path, List<String[]>> mounts = new HashMap<>(); // file -> [prefix, securedFlag]
        for (var entry : js.entrySet()) {
            String code = clean(entry.getValue());
            if (!code.contains(".use(")) continue;
            Matcher m = EX_MOUNT.matcher(code);
            while (m.find()) {
                String args = m.group(2);
                Path target = null;
                Matcher req = Pattern.compile("require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)").matcher(args);
                String before = args;
                if (req.find()) {
                    target = resolveModule(entry.getKey(), req.group(1));
                    before = args.substring(0, req.start());
                } else {
                    Matcher last = Pattern.compile("(\\w+)\\s*\\)\\s*;?\\s*$").matcher(args);
                    if (last.find()) {
                        target = resolveComponent(entry.getKey(), code, last.group(1));
                        before = args.substring(0, last.start());
                    }
                }
                if (target != null) {
                    mounts.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new String[]{m.group(1), AUTH_MIDDLEWARE.matcher(before).find() ? "1" : "0"});
                }
            }
        }
        for (var entry : js.entrySet()) {
            String code = clean(entry.getValue());
            if (!code.matches("(?s).*\\.(?:get|post|put|patch|delete)\\(.*")) continue;
            boolean fileSecured = Pattern.compile("(?m)^\\s*(?:router|app)\\.use\\(\\s*" + AUTH_MIDDLEWARE.pattern().replace("(?i)", "") + "\\s*[,)]",
                    Pattern.CASE_INSENSITIVE).matcher(code).find();
            Matcher m = EX_ROUTE.matcher(code);
            while (m.find()) {
                String receiver = m.group(1);
                String rest = m.group(4);
                int handlerStart = indexOfAny(rest, "(req", "async", "function", "=>", "(_");
                String middleware = handlerStart >= 0 ? rest.substring(0, handlerStart) : rest;
                boolean secured = fileSecured || AUTH_MIDDLEWARE.matcher(middleware).find();
                List<String[]> prefixes = receiver.equals("app") || receiver.equals("server")
                        ? List.<String[]>of(new String[]{"", "0"}) : mounts.getOrDefault(entry.getKey(), List.of());
                for (String[] p : prefixes) {
                    String path = (p[0] + m.group(3)).replaceAll("/{2,}", "/");
                    if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
                    out.add(new Endpoint(m.group(2).toUpperCase(Locale.ROOT), path, secured || "1".equals(p[1]), entry.getKey()));
                }
            }
        }
        return out;
    }

    private List<Endpoint> pythonEndpoints() {
        List<Endpoint> out = new ArrayList<>();
        if (py.isEmpty()) return out;
        Map<String, String> constants = new HashMap<>();
        Map<Path, String> cleaned = new LinkedHashMap<>();
        for (var e : py.entrySet()) {
            String c = e.getValue().replaceAll("(?s)\"\"\".*?\"\"\"|'''.*?'''", "\"\"").replaceAll("(?m)^\\s*#.*$", "");
            cleaned.put(e.getKey(), c);
            Matcher cm = PY_CONST.matcher(c);
            while (cm.find()) constants.putIfAbsent(cm.group(1), cm.group(2));
        }
        Map<Path, List<String[]>> mounts = new HashMap<>();
        for (var e : cleaned.entrySet()) {
            String code = e.getValue();
            if (!code.contains("include_router") && !code.contains("register_blueprint")) continue;
            Map<String, String> importedModules = new HashMap<>();
            Matcher imp = PY_FROM_IMPORT.matcher(code);
            while (imp.find()) {
                String mod = imp.group(1);
                for (String raw : imp.group(2).split(",")) {
                    String[] parts = raw.trim().split("\\s+as\\s+");
                    if (parts[0].isBlank()) continue;
                    String name = parts[0].trim();
                    String alias = parts.length > 1 ? parts[1].trim() : name;
                    boolean generic = name.matches("router|bp|blueprint|api|routes");
                    String stem = generic ? mod.replaceFirst("^.*\\.", "") : name;
                    importedModules.put(alias, stem);
                    importedModules.putIfAbsent(name, stem);
                }
            }
            Matcher inc = PY_INCLUDE.matcher(code);
            while (inc.find()) {
                String ident = inc.group(1).split("\\.")[0];
                String stem = importedModules.getOrDefault(ident, ident.replaceFirst("_(?:router|bp|blueprint)$", ""));
                Path target = cleaned.keySet().stream().filter(p -> p.getFileName().toString().equals(stem + ".py")).findFirst().orElse(null);
                if (target == null) continue;
                Matcher pre = PY_PREFIX_ARG.matcher(inc.group(2));
                String prefix = pre.find() ? evalPrefix(pre.group(1), constants) : "";
                if (prefix == null) continue;
                mounts.computeIfAbsent(target, k -> new ArrayList<>()).add(new String[]{prefix, PY_AUTH.matcher(inc.group(2)).find() ? "1" : "0"});
            }
        }
        for (var e : cleaned.entrySet()) {
            String code = e.getValue();
            boolean isFramework = code.contains("FastAPI") || code.contains("APIRouter") || code.contains("Flask") || code.contains("Blueprint");
            if (!isFramework) continue;
            boolean definesApp = code.contains("FastAPI(") || code.contains("Flask(");
            String routerPrefix = "";
            boolean routerSecured = false;
            Matcher decl = PY_ROUTER_DECL.matcher(code);
            if (decl.find()) {
                Matcher pre = PY_PREFIX_ARG.matcher(decl.group(1));
                if (pre.find()) routerPrefix = Optional.ofNullable(evalPrefix(pre.group(1), constants)).orElse("");
                routerSecured = PY_AUTH.matcher(decl.group(1)).find();
            }
            Matcher m = PY_ROUTE.matcher(code);
            while (m.find()) {
                String receiver = m.group(1);
                String kind = m.group(2);
                String path = m.group(3);
                String args = m.group(4) == null ? "" : m.group(4);
                if (path.contains("{") || path.contains("<")) continue;
                boolean secured = routerSecured || PY_AUTH.matcher(args + m.group(5) + m.group(6)).find();
                List<String> methods = new ArrayList<>();
                if (kind.equals("route")) {
                    Matcher meth = Pattern.compile("['\"](GET|POST|PUT|PATCH|DELETE)['\"]").matcher(args);
                    while (meth.find()) methods.add(meth.group(1));
                    if (methods.isEmpty()) methods.add("GET");
                } else {
                    methods.add(kind.toUpperCase(Locale.ROOT));
                }
                List<String[]> prefixes = receiver.equals("app") && definesApp ? List.<String[]>of(new String[]{"", "0"})
                        : mounts.getOrDefault(e.getKey(), List.of());
                for (String[] p : prefixes) {
                    String full = (p[0] + routerPrefix + (path.isEmpty() ? "" : (path.startsWith("/") ? path : "/" + path))).replaceAll("/{2,}", "/");
                    if (full.isEmpty()) full = "/";
                    for (String method : methods) out.add(new Endpoint(method, full, secured || "1".equals(p[1]), e.getKey()));
                }
            }
        }
        return out;
    }

    private static String evalPrefix(String raw, Map<String, String> constants) {
        String expr = raw.trim();
        boolean f = expr.startsWith("f");
        if (f) expr = expr.substring(1);
        expr = expr.substring(1, expr.length() - 1);
        if (f) {
            Matcher interp = Pattern.compile("\\{(?:\\w+\\.)?([A-Z][A-Z0-9_]+)\\}").matcher(expr);
            StringBuilder sb = new StringBuilder();
            while (interp.find()) {
                String v = constants.get(interp.group(1));
                if (v == null) return null;
                interp.appendReplacement(sb, Matcher.quoteReplacement(v));
            }
            interp.appendTail(sb);
            expr = sb.toString();
        }
        return expr.contains("{") ? null : expr;
    }

    private List<Endpoint> springEndpoints() {
        List<Endpoint> out = new ArrayList<>();
        for (var e : java.entrySet()) {
            String code = e.getValue();
            if (!code.contains("@RestController") && !code.contains("@Controller")) continue;
            String classPrefix = "";
            Matcher cm = SPRING_CLASS_MAPPING.matcher(code);
            if (cm.find()) {
                Matcher s = FIRST_STRING.matcher(cm.group(1));
                if (s.find()) classPrefix = s.group(1);
            }
            int classIdx = code.indexOf(" class ");
            boolean classSecured = classIdx > 0 && JAVA_SECURED.matcher(code.substring(0, classIdx)).find();
            Matcher m = SPRING_METHOD_MAPPING.matcher(code);
            while (m.find()) {
                String sub = "";
                if (m.group(2) != null) {
                    Matcher s = FIRST_STRING.matcher(m.group(2));
                    if (s.find()) sub = s.group(1);
                }
                int sigEnd = code.indexOf('{', m.end());
                String sig = sigEnd > 0 ? code.substring(m.end(), sigEnd) : "";
                int prevEnd = Math.max(code.lastIndexOf('}', m.start()), code.lastIndexOf(';', m.start()));
                String annotations = code.substring(Math.max(0, prevEnd), m.start());
                boolean secured = classSecured || JAVA_SECURED.matcher(annotations + sig).find();
                String path = ("/" + classPrefix + "/" + sub).replaceAll("/{2,}", "/");
                if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
                out.add(new Endpoint(m.group(1).toUpperCase(Locale.ROOT), path, secured, e.getKey()));
            }
        }
        return out;
    }

    private List<Endpoint> nestEndpoints() {
        List<Endpoint> out = new ArrayList<>();
        for (var e : js.entrySet()) {
            String code = e.getValue();
            Matcher c = NEST_CONTROLLER.matcher(code);
            if (!c.find()) continue;
            String prefix = c.group(1) == null ? "" : c.group(1);
            boolean classGuard = code.substring(0, c.start()).contains("@UseGuards") || code.substring(c.start(), Math.min(code.length(), c.end() + 120)).contains("@UseGuards");
            Matcher m = NEST_METHOD.matcher(code);
            while (m.find()) {
                String before = code.substring(Math.max(0, m.start() - 200), m.start());
                String after = code.substring(m.end(), Math.min(code.length(), m.end() + 200));
                boolean secured = classGuard || before.contains("@UseGuards") || after.split("\\(", 2)[0].contains("@UseGuards");
                String path = ("/" + prefix + "/" + (m.group(2) == null ? "" : m.group(2))).replaceAll("/{2,}", "/");
                if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
                out.add(new Endpoint(m.group(1).toUpperCase(Locale.ROOT), path, secured, e.getKey()));
            }
        }
        return out;
    }

    // ---- Helpers --------------------------------------------------------------------------------------------
    private static String clean(String code) {
        if (code == null) return "";
        return LINE_COMMENT.matcher(JSX_COMMENT.matcher(code).replaceAll("")).replaceAll("");
    }

    /** Finds JSX-like tags, tolerating `=>` and nested braces inside attributes. */
    static List<Tag> findTags(String code, Pattern open) {
        List<Tag> tags = new ArrayList<>();
        if (code == null) return tags;
        Matcher m = open.matcher(code);
        while (m.find()) {
            String name = m.group(1);
            int depth = 0;
            char quote = 0;
            int close = -1;
            for (int i = m.end(); i < code.length() && i < m.end() + 3000; i++) {
                char c = code.charAt(i);
                if (quote != 0) {
                    if (c == '\\') i++;
                    else if (c == quote) quote = 0;
                    continue;
                }
                if (c == '"' || c == '\'' || c == '`') { quote = c; continue; }
                if (c == '{') depth++;
                else if (c == '}') depth--;
                else if (c == '>' && depth == 0) { close = i; break; }
                else if (c == '<' && depth == 0 && i > m.end() && i + 1 < code.length() && code.charAt(i + 1) != '/') break; // not a tag (e.g. generics)
            }
            if (close < 0) continue;
            boolean selfClosing = code.charAt(close - 1) == '/';
            String attrs = code.substring(m.end(), selfClosing ? close - 1 : close);
            String inner = "";
            int end = close + 1;
            if (!selfClosing) {
                int closing = code.indexOf("</" + name, close);
                if (closing > 0 && closing - close < 4000) {
                    inner = code.substring(close + 1, closing);
                    end = closing;
                }
            }
            tags.add(new Tag(name, attrs, inner, m.start(), end));
        }
        return tags;
    }

    static String attr(String attrs, String name) {
        if (attrs == null) return null;
        Matcher m = Pattern.compile("(?<![\\w-])" + Pattern.quote(name) + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|\\{\\s*[\"'`]([^\"'`$]*)[\"'`]\\s*\\})").matcher(attrs);
        if (!m.find()) return null;
        String v = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        v = v == null ? null : v.trim();
        return v == null || v.isEmpty() ? null : v;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) if (v != null) return v;
        return null;
    }

    private static int indexOfAny(String s, String... needles) {
        int best = -1;
        for (String n : needles) {
            int i = s.indexOf(n);
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    private static String humanize(String name) {
        return name.replaceAll("(?<=[a-z])(?=[A-Z])", " ").replaceAll("[_-]", " ").replaceAll("\\s*Screen$", "").trim();
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private List<Path> withDirectImports(Path file) {
        List<Path> files = new ArrayList<>();
        files.add(file);
        String code = js.get(file);
        if (code == null) return files;
        Matcher m = IMPORT_DEFAULT.matcher(code);
        while (m.find() && files.size() < 8) {
            String module = m.group(2) != null ? m.group(2) : m.group(4);
            Path p = resolveModule(file, module);
            if (p != null && !files.contains(p)) files.add(p);
        }
        Matcher n = IMPORT_NAMED.matcher(code);
        while (n.find() && files.size() < 8) {
            Path p = resolveModule(file, n.group(2));
            if (p != null && !files.contains(p)) files.add(p);
        }
        return files;
    }

    /** Resolves a component identifier used in a file to the source file that defines it. */
    private Path resolveComponent(Path file, String code, String ident) {
        if (code == null || ident == null) return null;
        Matcher m = IMPORT_DEFAULT.matcher(code);
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(3);
            String module = m.group(2) != null ? m.group(2) : m.group(4);
            if (ident.equals(name)) return resolveModule(file, module);
        }
        Matcher n = IMPORT_NAMED.matcher(code);
        while (n.find()) {
            for (String part : n.group(1).split(",")) {
                String local = part.trim().replaceFirst("^.*\\s+as\\s+", "").trim();
                if (ident.equals(local)) return resolveModule(file, n.group(2));
            }
        }
        Matcher lazy = Pattern.compile("(?:const|let)\\s+" + Pattern.quote(ident) + "\\s*=\\s*(?:React\\.)?lazy\\(\\s*\\(\\)\\s*=>\\s*import\\(\\s*['\"]([^'\"]+)['\"]").matcher(code);
        if (lazy.find()) return resolveModule(file, lazy.group(1));
        if (Pattern.compile("(?:function|const|class)\\s+" + Pattern.quote(ident) + "\\b").matcher(code).find()) return file;
        return null;
    }

    private Path resolveModule(Path from, String spec) {
        if (spec == null) return null;
        List<Path> bases = new ArrayList<>();
        if (spec.startsWith(".")) {
            bases.add(from.getParent().resolve(spec).normalize());
        } else if (spec.startsWith("@/") || spec.startsWith("~/") || spec.startsWith("src/")) {
            String rest = spec.startsWith("src/") ? spec : spec.substring(2);
            for (Path dir = from.getParent(); dir != null && dir.startsWith(root); dir = dir.getParent()) {
                if (Files.exists(dir.resolve("package.json"))) {
                    bases.add(dir.resolve("src").resolve(rest).normalize());
                    bases.add(dir.resolve(rest).normalize());
                    break;
                }
            }
        } else {
            return null;
        }
        for (Path base : bases) {
            for (String suffix : List.of("", ".tsx", ".ts", ".jsx", ".js", "/index.tsx", "/index.ts", "/index.jsx", "/index.js")) {
                Path candidate = Path.of(base + suffix).normalize();
                if (js.containsKey(candidate)) return candidate;
            }
        }
        return null;
    }

    private static String componentBody(String code, String ident) {
        if (code == null || ident == null) return null;
        Matcher m = Pattern.compile("(?:function\\s+" + Pattern.quote(ident) + "\\s*\\(|(?:const|let)\\s+" + Pattern.quote(ident) + "\\s*[:=])").matcher(code);
        if (!m.find()) return null;
        int open = code.indexOf('{', m.end());
        int arrowParen = code.indexOf("=> (", m.end());
        if (arrowParen > 0 && (open < 0 || arrowParen < open)) open = arrowParen + 3;
        if (open < 0) return null;
        char o = code.charAt(open);
        char c = o == '(' ? ')' : '}';
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == o) depth++;
            else if (ch == c && --depth == 0) return code.substring(open, i + 1);
        }
        return null;
    }

    private static String functionBody(String code, String name) {
        Matcher m = Pattern.compile("(?:function\\s+" + Pattern.quote(name) + "\\s*\\(|(?:const|let|var)\\s+" + Pattern.quote(name)
                + "\\s*=\\s*(?:useCallback\\(\\s*)?(?:async\\s*)?(?:\\([^)]*\\)|\\w+)\\s*(?::\\s*[^=]+)?=>|" + Pattern.quote(name) + "\\s*\\([^)]*\\)\\s*\\{)").matcher(code);
        if (!m.find()) return null;
        int open = code.indexOf('{', m.end() - 1);
        if (open < 0) return null;
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == '{') depth++;
            else if (ch == '}' && --depth == 0) return code.substring(open, i + 1);
        }
        return null;
    }
}
