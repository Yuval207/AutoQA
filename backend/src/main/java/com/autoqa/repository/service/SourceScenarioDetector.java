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
    private static final Pattern MARKER = Pattern.compile("<(h[1-3]|label)\\b[^>]*>\\s*([^\\s<>{}&\"][^<>{}&\"]{0,99}?)\\s*</\\1>");
    private static final Pattern TITLE = Pattern.compile("(?i)<title>\\s*([^<>{}&%]+?)\\s*</title>");
    private static final Pattern RETURN = Pattern.compile("(?:\\breturn|=>)\\s*\\(?\\s*<");

    String generate(Path root, String projectName) throws IOException {
        Set<Path> sources = new LinkedHashSet<>();
        Map<String, String> pages = new TreeMap<>();
        try (var walk = RepositoryAnalyzer.walkSkipping(root, 7, SKIP)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.matches(".*\\.(?:jsx?|tsx?)") && !name.matches(".*\\.(?:test|spec|stories|min)\\..*")) {
                    sources.add(file.normalize());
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

        Map<Path, Set<String>> mounts = new HashMap<>();
        record Handler(Path file, String receiver, String path, boolean json) {}
        List<Handler> handlers = new ArrayList<>();
        for (Path file : sources) {
            String code = STANDALONE_COMMENT.matcher(Files.readString(file)).replaceAll("");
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
                        String view = Files.readString(component);
                        Matcher render = RETURN.matcher(view);
                        if (render.find()) {
                            // A marker inside a conditional/data-driven branch is not guaranteed to be rendered.
                            int conditional = view.indexOf('{', render.end());
                            Matcher marker = MARKER.matcher(view).region(render.start(), conditional < 0 ? view.length() : conditional);
                            if (marker.find()) addPage(pages, path, markerCheck(marker), root.relativize(component));
                        }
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
