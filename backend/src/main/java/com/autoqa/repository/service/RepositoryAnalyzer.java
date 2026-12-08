package com.autoqa.repository.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Analyzes repository structure to detect framework, package manager,
 * startup commands, routes, and configuration.
 */
@Service
public class RepositoryAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(RepositoryAnalyzer.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private static final Set<String> NON_SOURCE_DIRS = Set.of(
            "node_modules", ".git", "dist", "build", "target", ".next", ".nuxt",
            "out", "coverage", "__pycache__", ".venv", "venv", "vendor",
            ".gradle", ".idea", ".vscode", "__MACOSX"
    );
    private static final long MAX_SCAN_FILE_BYTES = 512L * 1024;
    private static final Pattern ROUTE_PATH_PATTERN = Pattern.compile("path=[\"']([^\"']+)[\"']");
    private static final Pattern PORT_PATTERN = Pattern.compile("(?:PORT|port)\\s*=\\s*(\\d{2,5})|process\\.env\\.PORT\\s*\\|\\|\\s*(\\d{2,5})|\\.listen\\(\\s*(\\d{2,5})|server\\.port\\s*=\\s*(\\d{2,5})");

    public record AnalysisBundle(String analysisJson, ArchitectureAnalysis architecture) {}

    /**
     * Same entries and order as {@link Files#walk(Path, int, FileVisitOption...)}, except it never
     * descends into directories named in {@code skipDirs}. Workspaces contain installed
     * node_modules, so walking into them and filtering afterwards is very slow.
     */
    public static Stream<Path> walkSkipping(Path start, int maxDepth, Set<String> skipDirs) throws IOException {
        List<Path> paths = new ArrayList<>();
        Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), maxDepth, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(start) && skipDirs.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                paths.add(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                paths.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return paths.stream();
    }

    public String analyze(Path rootPath) throws IOException {
        return analyzeWithArchitecture(rootPath).analysisJson();
    }

    public AnalysisBundle analyzeWithArchitecture(Path rootPath) throws IOException {
        ObjectNode result = mapper.createObjectNode();

        // 1. Deep Architecture & Multi-Service Detection (Frontend, Backend, Monorepo)
        ArchitectureAnalysis arch = detectArchitecture(rootPath);
        result.set("architectureAnalysis", mapper.valueToTree(arch));
        result.put("architecture", arch.architecture);
        result.put("confidence", arch.confidence);
        result.put("requiresConfirmation", arch.requiresConfirmation);
        result.set("detectedServices", mapper.valueToTree(arch.services));
        result.set("availableProfiles", mapper.valueToTree(arch.availableProfiles));
        if (arch.recommendedProfile != null) {
            result.set("recommendedProfile", mapper.valueToTree(arch.recommendedProfile));
        }

        // Detect package manager
        String packageManager = detectPackageManager(rootPath);
        if (packageManager.equals("unknown") && !arch.services.isEmpty()) {
            packageManager = arch.services.get(0).packageManager;
        }
        result.put("packageManager", packageManager);

        // Detect framework
        String framework = detectFramework(rootPath);
        if (framework.equals("unknown") && !arch.services.isEmpty()) {
            framework = arch.services.get(0).framework;
        }
        result.put("framework", framework);

        // Read package.json scripts
        ObjectNode scripts = readPackageScripts(rootPath);
        if (scripts != null) {
            result.set("scripts", scripts);
            if (scripts.has("start")) {
                result.put("startScript", scripts.get("start").asText());
            }
            if (scripts.has("dev")) {
                result.put("devScript", scripts.get("dev").asText());
            }
        }

        // Detect entry points
        ArrayNode entryPoints = detectEntryPoints(rootPath);
        result.set("entryPoints", entryPoints);

        // Detect routes (for React apps)
        ArrayNode routes = detectRoutes(rootPath, arch);
        result.set("detectedRoutes", routes);

        // File structure summary
        ArrayNode structure = buildStructureSummary(rootPath);
        result.set("structure", structure);

        // Detect dependencies
        ObjectNode deps = readDependencies(rootPath);
        if (deps != null) {
            result.set("dependencies", deps);
        }

        // Required environment variables
        ArrayNode envVars = detectEnvironmentVariables(rootPath);
        result.set("requiredEnvVars", envVars);

        // Warnings & detection notes
        ArrayNode warnings = mapper.createArrayNode();
        for (String note : arch.detectionNotes) {
            warnings.add(note);
        }
        if (framework.equals("unknown") && arch.services.isEmpty()) {
            warnings.add("Could not detect framework. Manual configuration may be required.");
        }
        if (packageManager.equals("unknown") && arch.services.isEmpty()) {
            warnings.add("Could not detect package manager.");
        }
        result.set("warnings", warnings);

        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
        return new AnalysisBundle(json, arch);
    }

    public String detectProjectType(Path rootPath) {
        if (Files.exists(rootPath.resolve("package.json"))) {
            String framework = detectFramework(rootPath);
            return switch (framework) {
                case "vite", "react-vite" -> "REACT_VITE";
                case "create-react-app" -> "REACT_CRA";
                case "next" -> "NEXTJS";
                case "expo" -> "EXPO_WEB";
                default -> "NODEJS";
            };
        }
        if (Files.exists(rootPath.resolve("pom.xml"))) return "JAVA_MAVEN";
        if (Files.exists(rootPath.resolve("build.gradle"))) return "JAVA_GRADLE";
        return "UNKNOWN";
    }

    private String detectPackageManager(Path root) {
        if (Files.exists(root.resolve("pnpm-lock.yaml"))) return "pnpm";
        if (Files.exists(root.resolve("yarn.lock"))) return "yarn";
        if (Files.exists(root.resolve("package-lock.json"))) return "npm";
        if (Files.exists(root.resolve("package.json"))) return "npm";
        return "unknown";
    }

    private String detectFramework(Path root) {
        try {
            if (Files.exists(root.resolve("vite.config.ts")) || Files.exists(root.resolve("vite.config.js"))) {
                return "react-vite";
            }
            if (Files.exists(root.resolve("next.config.js")) || Files.exists(root.resolve("next.config.mjs"))
                    || Files.exists(root.resolve("next.config.ts")) || Files.exists(root.resolve("next.config.mts"))) {
                return "next";
            }

            Path packageJson = root.resolve("package.json");
            if (Files.exists(packageJson)) {
                String content = Files.readString(packageJson);
                if (content.contains("\"react-scripts\"")) return "create-react-app";
                if (content.contains("\"vite\"")) return "vite";
                if (content.contains("\"next\"")) return "next";
                if (content.contains("\"expo\"")) return "expo";
            }
        } catch (IOException e) {
            log.warn("Error detecting framework", e);
        }
        return "unknown";
    }

    private ObjectNode readPackageScripts(Path root) {
        try {
            Path packageJson = root.resolve("package.json");
            if (Files.exists(packageJson)) {
                var tree = mapper.readTree(Files.readString(packageJson));
                if (tree.has("scripts")) {
                    return (ObjectNode) tree.get("scripts");
                }
            }
        } catch (IOException e) {
            log.warn("Error reading package.json scripts", e);
        }
        return null;
    }

    private ObjectNode readDependencies(Path root) {
        try {
            Path packageJson = root.resolve("package.json");
            if (Files.exists(packageJson)) {
                var tree = mapper.readTree(Files.readString(packageJson));
                ObjectNode deps = mapper.createObjectNode();
                if (tree.has("dependencies")) {
                    deps.set("dependencies", tree.get("dependencies"));
                }
                if (tree.has("devDependencies")) {
                    deps.set("devDependencies", tree.get("devDependencies"));
                }
                return deps;
            }
        } catch (IOException e) {
            log.warn("Error reading dependencies", e);
        }
        return null;
    }

    private ArrayNode detectEntryPoints(Path root) {
        ArrayNode entries = mapper.createArrayNode();
        String[] candidates = {
                "src/main.tsx", "src/main.jsx", "src/main.ts", "src/main.js",
                "src/index.tsx", "src/index.jsx", "src/index.ts", "src/index.js",
                "src/App.tsx", "src/App.jsx", "src/App.ts", "src/App.js",
                "index.html", "public/index.html"
        };
        for (String candidate : candidates) {
            if (Files.exists(root.resolve(candidate))) {
                entries.add(candidate);
            }
        }
        return entries;
    }

    private ArrayNode detectRoutes(Path root, ArchitectureAnalysis arch) {
        ArrayNode routes = mapper.createArrayNode();
        Set<String> seen = new LinkedHashSet<>();
        List<Path> srcDirs = new ArrayList<>();
        if (Files.isDirectory(root.resolve("src"))) {
            srcDirs.add(root.resolve("src"));
        }
        if (arch != null && arch.services != null) {
            for (DetectedService svc : arch.services) {
                if ("FRONTEND".equalsIgnoreCase(svc.type) && svc.directory != null && !svc.directory.equals(".")) {
                    Path svcSrc = root.resolve(svc.directory).resolve("src");
                    if (Files.isDirectory(svcSrc)) {
                        srcDirs.add(svcSrc);
                    }
                }
            }
        }

        for (Path srcDir : srcDirs) {
            try (Stream<Path> walk = walkSkipping(srcDir, 4, NON_SOURCE_DIRS)) {
                walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().matches(".*\\.(tsx|jsx|ts|js)$"))
                        .forEach(file -> {
                            String content = readSmallTextFile(file);
                            if (content == null) return;
                            Matcher matcher = ROUTE_PATH_PATTERN.matcher(content);
                            while (matcher.find()) {
                                String route = matcher.group(1);
                                if (!route.startsWith("http") && seen.add(route)) {
                                    routes.add(route);
                                }
                            }
                        });
            } catch (IOException e) {
                log.warn("Error detecting routes", e);
            }
        }

        if (routes.isEmpty()) {
            routes.add("/");
        }
        return routes;
    }

    private String readSmallTextFile(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_SCAN_FILE_BYTES) {
                return null;
            }
            return Files.readString(file);
        } catch (IOException ignored) {
            return null;
        }
    }

    private ArrayNode detectEnvironmentVariables(Path root) {
        ArrayNode envVars = mapper.createArrayNode();
        try {
            // Check for .env.example or .env.sample
            for (String envFile : List.of(".env.example", ".env.sample", ".env.local.example")) {
                Path envPath = root.resolve(envFile);
                if (Files.exists(envPath)) {
                    Files.readAllLines(envPath).stream()
                            .filter(line -> !line.trim().startsWith("#") && line.contains("="))
                            .map(line -> line.split("=")[0].trim())
                            .filter(key -> !key.isEmpty())
                            .forEach(envVars::add);
                    break;
                }
            }
        } catch (IOException e) {
            log.warn("Error detecting environment variables", e);
        }
        return envVars;
    }

    private ArrayNode buildStructureSummary(Path root) {
        ArrayNode structure = mapper.createArrayNode();
        try (Stream<Path> walk = walkSkipping(root, 2, NON_SOURCE_DIRS)) {
            walk.filter(p -> !p.equals(root))
                    .limit(200)
                    .forEach(path -> {
                        String relative = root.relativize(path).toString();
                        if (Files.isDirectory(path)) {
                            structure.add(relative + "/");
                        } else {
                            structure.add(relative);
                        }
                    });
        } catch (IOException e) {
            log.warn("Error building structure summary", e);
        }
        return structure;
    }

    /**
     * Deeply analyzes codebase files to auto-generate project-specific feature specifications.
     */
    public String generateFeatureSpecFromCodebase(Path rootPath, String projectType) {
        String projectName = rootPath.getFileName() != null ? rootPath.getFileName().toString() : "Application";

        Path packageJson = rootPath.resolve("package.json");
        if (Files.exists(packageJson)) {
            try {
                var tree = mapper.readTree(Files.readString(packageJson));
                if (tree.has("name") && !tree.get("name").asText().isBlank()) {
                    projectName = tree.get("name").asText();
                }
            } catch (Exception ignored) {}
        }

        try {
            String title = formatTitle(projectName);
            String grounded = new SourceScenarioDetector().generate(rootPath, title);
            String e2e = "";
            try {
                e2e = new E2EScenarioGenerator().generate(rootPath, title);
            } catch (RuntimeException e) {
                log.warn("End-to-end scenario generation failed; keeping source-backed checks only", e);
            }
            if (grounded.isBlank()) return e2e;
            return e2e.isBlank() ? grounded : grounded + "\n" + e2e;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Could not read the project while detecting scenarios", e);
        }
    }

    private String formatTitle(String name) {
        if (name == null || name.isBlank()) return "Application";
        String cleaned = name.replaceAll("[-_]", " ").trim();
        StringBuilder res = new StringBuilder();
        for (String word : cleaned.split("\\s+")) {
            if (!word.isEmpty()) {
                res.append(Character.toUpperCase(word.charAt(0)))
                        .append(word.substring(1).toLowerCase())
                        .append(" ");
            }
        }
        return res.toString().trim();
    }

    public static class DetectedService {
        public String name;
        public String type; // "FRONTEND", "BACKEND", "STANDALONE"
        public String directory; // "Client", "server", "."
        public String framework;
        public String packageManager;
        public String installCommand;
        public String startupCommand;
        public int port;
        public String healthCheckPath;
        public Map<String, String> scripts = new LinkedHashMap<>();
    }

    public static class ExecutionProfile {
        public String id;
        public String name;
        public String description;
        public String workingDirectory;
        public String installCommand;
        public String startupCommand;
        public int port;
        public String healthCheckPath;
        public boolean isRecommended;
    }

    public static class ArchitectureAnalysis {
        public String architecture; // "FULLSTACK_SPLIT", "FRONTEND_ONLY", "BACKEND_ONLY", "MONOLITH", "UNKNOWN"
        public String confidence; // "HIGH", "MEDIUM", "LOW"
        public String description;
        public boolean requiresConfirmation = true;
        public List<DetectedService> services = new ArrayList<>();
        public ExecutionProfile recommendedProfile;
        public List<ExecutionProfile> availableProfiles = new ArrayList<>();
        public List<String> detectionNotes = new ArrayList<>();
    }

    public ArchitectureAnalysis detectArchitecture(Path rootPath) {
        ArchitectureAnalysis analysis = new ArchitectureAnalysis();
        List<DetectedService> services = new ArrayList<>();

        // 1. Gather candidate directories (root + immediate subdirectories + packages/apps)
        List<Path> candidateDirs = new ArrayList<>();
        candidateDirs.add(rootPath);

        try (Stream<Path> stream = Files.list(rootPath)) {
            stream.filter(Files::isDirectory).forEach(dir -> {
                String name = dir.getFileName().toString();
                if (!name.startsWith(".") &&
                    !name.equals("node_modules") &&
                    !name.equals("dist") &&
                    !name.equals("build") &&
                    !name.equals("target") &&
                    !name.equals("logs") &&
                    !name.equals("__MACOSX")) {
                    candidateDirs.add(dir);

                    // Check monorepo packages/ or apps/
                    if (name.equals("packages") || name.equals("apps")) {
                        try (Stream<Path> subStream = Files.list(dir)) {
                            subStream.filter(Files::isDirectory).forEach(candidateDirs::add);
                        } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception ignored) {}

        // 2. Inspect each candidate directory
        for (Path dir : candidateDirs) {
            DetectedService svc = inspectDirectory(dir, rootPath);
            if (svc != null) {
                services.add(svc);
            }
        }

        // If root was checked and subdirectories also had services, avoid duplicate root if root is just wrapper
        if (services.size() > 1) {
            services.removeIf(s -> s.directory.equals(".") &&
                    (services.stream().anyMatch(other -> !other.directory.equals("."))));
        }

        analysis.services = services;

        // 3. Classify Architecture & Generate Execution Profiles
        DetectedService frontend = services.stream()
                .filter(s -> "FRONTEND".equalsIgnoreCase(s.type))
                .min(Comparator.comparingInt(s -> servicePriority(s.directory, true)))
                .orElse(null);
        DetectedService backend = services.stream()
                .filter(s -> "BACKEND".equalsIgnoreCase(s.type))
                .min(Comparator.comparingInt(s -> servicePriority(s.directory, false)))
                .orElse(null);

        if (frontend != null && backend != null) {
            analysis.architecture = "FULLSTACK_SPLIT";
            analysis.confidence = "HIGH";
            analysis.description = "Separate Frontend ('" + frontend.directory + "') and Backend ('" + backend.directory + "') detected";
            analysis.detectionNotes.add("Identified independent frontend (" + frontend.framework + ") and backend (" + backend.framework + ") services.");

            // Profile 1: Fullstack Compound
            ExecutionProfile fullstack = new ExecutionProfile();
            fullstack.id = "fullstack";
            fullstack.name = "Fullstack Integrated (Recommended)";
            fullstack.description = "Runs both backend API (" + backend.directory + ") and frontend web app (" + frontend.directory + ") so browser tests interact with live endpoints.";
            fullstack.workingDirectory = ".";
            fullstack.installCommand = "(cd " + backend.directory + " && " + backend.installCommand + ") && (cd " + frontend.directory + " && " + frontend.installCommand + ")";
            String backendRunCmd = backend.startupCommand.contains("PORT=") ? backend.startupCommand : "PORT=" + backend.port + " " + backend.startupCommand;
            fullstack.startupCommand = "(cd " + backend.directory + " && " + backendRunCmd + ") & (cd " + frontend.directory + " && " + frontend.startupCommand + ")";
            fullstack.port = frontend.port;
            fullstack.healthCheckPath = frontend.healthCheckPath;
            fullstack.isRecommended = true;

            // Profile 2: Frontend Only
            ExecutionProfile frontOnly = new ExecutionProfile();
            frontOnly.id = "frontend_only";
            frontOnly.name = "Frontend Web UI Only (" + frontend.directory + ")";
            frontOnly.description = "Starts only the frontend application on port " + frontend.port + ".";
            frontOnly.workingDirectory = ".";
            frontOnly.installCommand = "(cd " + frontend.directory + " && " + frontend.installCommand + ")";
            frontOnly.startupCommand = "(cd " + frontend.directory + " && " + frontend.startupCommand + ")";
            frontOnly.port = frontend.port;
            frontOnly.healthCheckPath = frontend.healthCheckPath;
            frontOnly.isRecommended = false;

            // Profile 3: Backend API Only
            ExecutionProfile backOnly = new ExecutionProfile();
            backOnly.id = "backend_only";
            backOnly.name = "Backend API Only (" + backend.directory + ")";
            backOnly.description = "Starts only the backend API service on port " + backend.port + ".";
            backOnly.workingDirectory = ".";
            backOnly.installCommand = "(cd " + backend.directory + " && " + backend.installCommand + ")";
            backOnly.startupCommand = "(cd " + backend.directory + " && " + backend.startupCommand + ")";
            backOnly.port = backend.port;
            backOnly.healthCheckPath = backend.healthCheckPath;
            backOnly.isRecommended = false;

            analysis.recommendedProfile = fullstack;
            analysis.availableProfiles.add(fullstack);
            analysis.availableProfiles.add(frontOnly);
            analysis.availableProfiles.add(backOnly);

        } else if (frontend != null) {
            analysis.architecture = "FRONTEND_ONLY";
            analysis.confidence = "HIGH";
            analysis.description = "Single Frontend Application ('" + frontend.directory + "') detected";
            analysis.detectionNotes.add("Identified frontend web application powered by " + frontend.framework + ".");

            ExecutionProfile frontOnly = new ExecutionProfile();
            frontOnly.id = "frontend_only";
            frontOnly.name = "Frontend Web App";
            frontOnly.description = "Executes frontend UI on port " + frontend.port + ".";
            frontOnly.workingDirectory = frontend.directory;
            frontOnly.installCommand = frontend.installCommand;
            frontOnly.startupCommand = frontend.startupCommand;
            frontOnly.port = frontend.port;
            frontOnly.healthCheckPath = frontend.healthCheckPath;
            frontOnly.isRecommended = true;

            analysis.recommendedProfile = frontOnly;
            analysis.availableProfiles.add(frontOnly);

        } else if (backend != null) {
            analysis.architecture = "BACKEND_ONLY";
            analysis.confidence = "HIGH";
            analysis.description = "Single Backend API ('" + backend.directory + "') detected";
            analysis.detectionNotes.add("Identified backend service powered by " + backend.framework + ".");

            ExecutionProfile backOnly = new ExecutionProfile();
            backOnly.id = "backend_only";
            backOnly.name = "Backend Service";
            backOnly.description = "Executes backend API on port " + backend.port + ".";
            backOnly.workingDirectory = backend.directory;
            backOnly.installCommand = backend.installCommand;
            backOnly.startupCommand = backend.startupCommand;
            backOnly.port = backend.port;
            backOnly.healthCheckPath = backend.healthCheckPath;
            backOnly.isRecommended = true;

            analysis.recommendedProfile = backOnly;
            analysis.availableProfiles.add(backOnly);

        } else if (!services.isEmpty()) {
            DetectedService standalone = services.get(0);
            analysis.architecture = "MONOLITH";
            analysis.confidence = "HIGH";
            analysis.description = "Monolithic application ('" + standalone.directory + "') detected";

            ExecutionProfile prof = new ExecutionProfile();
            prof.id = "monolith";
            prof.name = standalone.name;
            prof.description = "Executes application on port " + standalone.port + ".";
            prof.workingDirectory = standalone.directory;
            prof.installCommand = standalone.installCommand;
            prof.startupCommand = standalone.startupCommand;
            prof.port = standalone.port;
            prof.healthCheckPath = standalone.healthCheckPath;
            prof.isRecommended = true;

            analysis.recommendedProfile = prof;
            analysis.availableProfiles.add(prof);

        } else {
            analysis.architecture = "UNKNOWN";
            analysis.confidence = "LOW";
            analysis.description = "Could not automatically determine project architecture. Please select or customize setup.";
            analysis.detectionNotes.add("No package.json, pom.xml, or build scripts detected. Please configure startup command manually.");

            // Provide default Node.js and React presets for manual confirmation
            ExecutionProfile presetNode = new ExecutionProfile();
            presetNode.id = "node_preset";
            presetNode.name = "Node.js Web App Preset";
            presetNode.description = "Standard Node.js start command";
            presetNode.workingDirectory = ".";
            presetNode.installCommand = "npm install";
            presetNode.startupCommand = "npm start";
            presetNode.port = 3000;
            presetNode.healthCheckPath = "/";
            presetNode.isRecommended = true;

            ExecutionProfile presetVite = new ExecutionProfile();
            presetVite.id = "vite_preset";
            presetVite.name = "Vite React Preset";
            presetVite.description = "Vite dev server on port 5173";
            presetVite.workingDirectory = ".";
            presetVite.installCommand = "npm install";
            presetVite.startupCommand = "npm run dev -- --host 0.0.0.0";
            presetVite.port = 5173;
            presetVite.healthCheckPath = "/";
            presetVite.isRecommended = false;

            analysis.recommendedProfile = presetNode;
            analysis.availableProfiles.add(presetNode);
            analysis.availableProfiles.add(presetVite);
        }

        return analysis;
    }

    private DetectedService inspectDirectory(Path dir, Path rootPath) {
        Path packageJson = dir.resolve("package.json");
        Path pomXml = dir.resolve("pom.xml");
        Path buildGradle = dir.resolve("build.gradle");
        Path requirementsTxt = dir.resolve("requirements.txt");
        Path pyprojectToml = dir.resolve("pyproject.toml");
        Path managePy = dir.resolve("manage.py");

        boolean hasPackageJson = Files.exists(packageJson);
        boolean hasPom = Files.exists(pomXml);
        boolean hasGradle = Files.exists(buildGradle);
        boolean hasRequirements = Files.exists(requirementsTxt);
        boolean hasPyproject = Files.exists(pyprojectToml);
        boolean hasManagePy = Files.exists(managePy);
        boolean hasPyEntry = Files.exists(dir.resolve("app.py")) || Files.exists(dir.resolve("main.py")) || Files.exists(dir.resolve("app/main.py"));
        boolean hasServerJs = Files.exists(dir.resolve("server.js"));
        boolean hasAppJs = Files.exists(dir.resolve("app.js"));
        boolean hasIndexHtml = Files.exists(dir.resolve("index.html")) || Files.exists(dir.resolve("public/index.html"));

        if (!hasPackageJson && !hasPom && !hasGradle && !hasRequirements && !hasPyproject && !hasManagePy && !hasPyEntry && !hasServerJs && !hasAppJs && !hasIndexHtml) {
            return null;
        }

        String relPath = rootPath.relativize(dir).toString();
        if (relPath.isBlank()) relPath = ".";
        String dirNameLower = dir.getFileName() != null ? dir.getFileName().toString().toLowerCase() : "";

        DetectedService svc = new DetectedService();
        svc.directory = relPath;
        svc.packageManager = detectPackageManager(dir);

        // Read package.json if present
        String pkgContent = "";
        com.fasterxml.jackson.databind.JsonNode pkgTree = null;
        if (hasPackageJson) {
            try {
                pkgContent = Files.readString(packageJson);
                pkgTree = mapper.readTree(pkgContent);
                if (pkgTree.has("scripts") && pkgTree.get("scripts").isObject()) {
                    pkgTree.get("scripts").fields().forEachRemaining(entry -> {
                        svc.scripts.put(entry.getKey(), entry.getValue().asText());
                    });
                }
            } catch (Exception ignored) {}
        }

        // Framework Detection
        if (Files.exists(dir.resolve("vite.config.ts")) || Files.exists(dir.resolve("vite.config.js")) || pkgContent.contains("\"vite\"")) {
            svc.framework = "Vite (React)";
            svc.type = "FRONTEND";
            svc.port = detectPortInDir(dir, 5173);
            svc.healthCheckPath = "/";
            svc.installCommand = "npm install";
            svc.startupCommand = svc.scripts.containsKey("dev") ? "npm run dev -- --host 0.0.0.0" : "npm start";
        } else if (Files.exists(dir.resolve("next.config.js")) || Files.exists(dir.resolve("next.config.mjs"))
                || Files.exists(dir.resolve("next.config.ts")) || Files.exists(dir.resolve("next.config.mts")) || pkgContent.contains("\"next\"")) {
            svc.framework = "Next.js";
            svc.type = "FRONTEND";
            svc.port = detectPortInDir(dir, 3000);
            svc.healthCheckPath = "/";
            svc.installCommand = "npm install";
            svc.startupCommand = "npm run dev";
        } else if (pkgContent.contains("\"react-scripts\"")) {
            svc.framework = "Create React App";
            svc.type = "FRONTEND";
            svc.port = detectPortInDir(dir, 3000);
            svc.healthCheckPath = "/";
            svc.installCommand = "npm install";
            svc.startupCommand = "npm start";
        } else if (pkgContent.contains("\"expo\"")) {
            svc.framework = "Expo (React Native Web)";
            svc.type = "FRONTEND";
            svc.port = detectPortInDir(dir, 19006);
            svc.healthCheckPath = "/";
            svc.installCommand = "npm install";
            svc.startupCommand = "CI=1 BROWSER=none npx expo start --web --port " + svc.port;
        } else if (hasPom) {
            svc.framework = "Spring Boot (Maven)";
            svc.type = "BACKEND";
            svc.port = detectPortInDir(dir, 8080);
            svc.healthCheckPath = "/actuator/health";
            svc.installCommand = "mvn clean install -DskipTests";
            svc.startupCommand = "mvn spring-boot:run";
            svc.packageManager = "maven";
        } else if (hasGradle) {
            svc.framework = "Spring Boot (Gradle)";
            svc.type = "BACKEND";
            svc.port = detectPortInDir(dir, 8080);
            svc.healthCheckPath = "/actuator/health";
            svc.installCommand = "./gradlew build -x test";
            svc.startupCommand = "./gradlew bootRun";
            svc.packageManager = "gradle";
        } else if (hasRequirements || hasPyproject || hasManagePy || hasPyEntry) {
            svc.type = "BACKEND";
            svc.port = detectPortInDir(dir, 8000);
            svc.healthCheckPath = "/";
            svc.installCommand = hasRequirements
                    ? "python3 -m venv .venv && .venv/bin/python -m pip install -r requirements.txt"
                    : (hasPyproject ? "python3 -m venv .venv && .venv/bin/python -m pip install ." : "");
            svc.packageManager = "pip";
            String pyExec = svc.installCommand.isEmpty() ? "python3" : ".venv/bin/python";

            String pyDeps = ((readSmallTextFile(requirementsTxt) != null ? readSmallTextFile(requirementsTxt) : "")
                    + "\n" + (readSmallTextFile(pyprojectToml) != null ? readSmallTextFile(pyprojectToml) : "")).toLowerCase(Locale.ROOT);
            String appMainCode = readSmallTextFile(dir.resolve("app/main.py"));
            String rootMainCode = readSmallTextFile(dir.resolve("main.py"));
            String rootAppCode = readSmallTextFile(dir.resolve("app.py"));

            if (pyDeps.contains("fastapi") || pyDeps.contains("uvicorn")
                    || (appMainCode != null && appMainCode.contains("FastAPI"))
                    || (rootMainCode != null && rootMainCode.contains("FastAPI"))) {
                svc.framework = "FastAPI (Python)";
                String moduleTarget = Files.exists(dir.resolve("app/main.py")) ? "app.main:app"
                        : Files.exists(dir.resolve("src/main.py")) ? "src.main:app"
                        : Files.exists(dir.resolve("main.py")) ? "main:app" : "app:app";
                svc.startupCommand = pyExec + " -m uvicorn " + moduleTarget + " --host 0.0.0.0 --port " + svc.port;
            } else if (pyDeps.contains("flask") || (rootAppCode != null && rootAppCode.contains("Flask"))) {
                svc.framework = "Flask (Python)";
                if (rootAppCode != null && rootAppCode.contains(".run(")) {
                    svc.startupCommand = pyExec + " app.py";
                } else if (rootMainCode != null && rootMainCode.contains(".run(")) {
                    svc.startupCommand = pyExec + " main.py";
                } else {
                    svc.startupCommand = pyExec + " -m flask --app app run --host 0.0.0.0 --port " + svc.port;
                }
            } else if (hasManagePy || pyDeps.contains("django")) {
                svc.framework = "Django (Python)";
                svc.startupCommand = pyExec + " manage.py runserver 0.0.0.0:" + svc.port;
            } else {
                svc.framework = "Python Service";
                String entry = Files.exists(dir.resolve("app.py")) ? "app.py"
                        : Files.exists(dir.resolve("main.py")) ? "main.py"
                        : Files.exists(dir.resolve("app/main.py")) ? "app/main.py" : "src/main.py";
                svc.startupCommand = pyExec + " " + entry;
            }
        } else if (pkgContent.contains("\"express\"") || pkgContent.contains("\"fastify\"") || pkgContent.contains("\"@nestjs/core\"") || hasServerJs) {
            svc.framework = pkgContent.contains("\"@nestjs/core\"") ? "NestJS" : "Express (Node.js)";
            svc.type = "BACKEND";
            svc.port = detectPortInDir(dir, 4000);
            
            boolean hasExplicitHealth = false;
            try (var stream = walkSkipping(dir, 2, NON_SOURCE_DIRS)) {
                hasExplicitHealth = stream.anyMatch(p -> {
                    String name = p.getFileName().toString();
                    if (!name.endsWith(".js") && !name.endsWith(".ts")) return false;
                    String content = readSmallTextFile(p);
                    return content != null && content.contains("/health");
                });
            } catch (Exception ignored) {}
            svc.healthCheckPath = hasExplicitHealth ? "/health" : "/";
            svc.installCommand = "npm install";
            if (svc.scripts.containsKey("start")) {
                svc.startupCommand = "npm start";
            } else if (hasServerJs) {
                svc.startupCommand = "node server.js";
            } else if (Files.exists(dir.resolve("src/index.js"))) {
                svc.startupCommand = "node src/index.js";
            } else {
                svc.startupCommand = "node index.js";
            }
        } else if (hasIndexHtml) {
            svc.framework = "Static Web / HTML";
            svc.type = "FRONTEND";
            svc.port = 5173;
            svc.healthCheckPath = "/";
            svc.installCommand = hasPackageJson ? "npm install" : "";
            svc.startupCommand = hasPackageJson && svc.scripts.containsKey("dev") ? "npm run dev" : "npx serve -l 5173";
        } else {
            svc.framework = "Node.js Application";
            svc.type = dirNameLower.contains("client") || dirNameLower.contains("front") || dirNameLower.contains("ui") ? "FRONTEND" : "BACKEND";
            svc.port = detectPortInDir(dir, 3000);
            svc.healthCheckPath = "/";
            svc.installCommand = "npm install";
            svc.startupCommand = svc.scripts.containsKey("start") ? "npm start" : (svc.scripts.containsKey("dev") ? "npm run dev" : "node index.js");
        }

        // Secondary classification refinement based on directory name
        if (dirNameLower.contains("client") || dirNameLower.contains("frontend") || dirNameLower.contains("web") || dirNameLower.contains("ui")) {
            svc.type = "FRONTEND";
        } else if (dirNameLower.contains("server") || dirNameLower.contains("backend") || dirNameLower.contains("api") || dirNameLower.contains("service")) {
            svc.type = "BACKEND";
        }

        svc.name = svc.type.equals("FRONTEND") ? "Frontend Web UI (" + relPath + ")" : "Backend API Service (" + relPath + ")";
        return svc;
    }

    private int detectPortInDir(Path dir, int fallbackPort) {
        // 1. Check .env files
        for (String envFile : List.of(".env", ".env.local", ".env.example")) {
            Path p = dir.resolve(envFile);
            if (Files.exists(p)) {
                try {
                    for (String line : Files.readAllLines(p)) {
                        line = line.trim();
                        if (line.startsWith("PORT=") || line.startsWith("VITE_PORT=") || line.startsWith("SERVER_PORT=")) {
                            String[] parts = line.split("=", 2);
                            if (parts.length > 1) {
                                int val = Integer.parseInt(parts[1].trim().replaceAll("[^0-9]", ""));
                                if (val > 0 && val < 65536) return val;
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        // 2. Prioritize likely entrypoint/config files first, then scan remaining eligible files
        List<String> priorityFiles = List.of(
                "server.js", "index.js", "app.js", "main.ts", "server.ts", "index.ts",
                "src/server.js", "src/index.js", "src/app.js", "src/main.ts", "src/index.ts",
                "vite.config.ts", "vite.config.js",
                "src/main/resources/application.yml", "src/main/resources/application.properties"
        );
        for (String rel : priorityFiles) {
            String content = readSmallTextFile(dir.resolve(rel));
            if (content != null) {
                Integer found = extractPort(content);
                if (found != null) return found;
            }
        }

        try (Stream<Path> stream = walkSkipping(dir, 2, NON_SOURCE_DIRS)) {
            List<Path> candidates = stream.filter(p -> {
                if (!Files.isRegularFile(p)) return false;
                String name = p.getFileName().toString();
                return name.endsWith(".js") || name.endsWith(".ts") || name.endsWith(".properties") || name.endsWith(".yml");
            }).toList();

            for (Path candidate : candidates) {
                String content = readSmallTextFile(candidate);
                if (content == null) continue;
                Integer found = extractPort(content);
                if (found != null) return found;
            }
        } catch (Exception ignored) {}

        return fallbackPort;
    }

    private Integer extractPort(String content) {
        Matcher m = PORT_PATTERN.matcher(content);
        if (m.find()) {
            for (int g = 1; g <= m.groupCount(); g++) {
                if (m.group(g) != null) {
                    int p = Integer.parseInt(m.group(g));
                    if (p >= 80 && p <= 65535) return p;
                }
            }
        }
        return null;
    }

    private int servicePriority(String directory, boolean isFrontend) {
        if (directory == null) return 50;
        String lower = directory.toLowerCase(Locale.ROOT);
        String base = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
        if (base.startsWith("demo-") || base.startsWith("demo_") || base.equals("demo")
                || base.startsWith("sample-") || base.startsWith("sample_") || base.equals("sample")
                || base.startsWith("example-") || base.startsWith("example_") || base.equals("example")
                || base.contains("vulnerable")) {
            return 100;
        }
        if (isFrontend) {
            if (base.equals("frontend") || base.equals("web") || base.equals("client") || base.equals("ui")) return 1;
            if (base.equals("app")) return 2;
        } else {
            if (base.equals("backend") || base.equals("server") || base.equals("api")) return 1;
            if (base.equals("service")) return 2;
        }
        return 10;
    }
}
