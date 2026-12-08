package com.autoqa.project.service;

import com.autoqa.auth.entity.User;
import com.autoqa.common.exception.BadRequestException;
import com.autoqa.common.exception.ForbiddenException;
import com.autoqa.common.exception.ResourceNotFoundException;
import com.autoqa.feature.repository.FeatureSpecificationRepository;
import com.autoqa.feature.service.FeatureParserService;
import com.autoqa.project.dto.*;
import com.autoqa.project.entity.*;
import com.autoqa.project.repository.*;
import com.autoqa.repository.service.GitHubRepositoryFetcher;
import com.autoqa.repository.service.RepositoryAnalyzer;
import com.autoqa.testplan.repository.TestScenarioRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            "node_modules", ".git", "dist", "build", ".next", "__pycache__",
            ".gradle", "target", ".idea", ".vscode", "coverage", ".nyc_output",
            "__MACOSX"
    );

    private static final long MAX_ENTRIES = 200000;
    private static final long MAX_TOTAL_SIZE = 2048L * 1024 * 1024; // 2GB

    private static final Set<String> SCAN_EXCLUDED_DIRS = Set.of(
            "node_modules", ".git", "dist", "build", "target", ".next", "__pycache__",
            ".gradle", ".idea", ".vscode", "coverage", ".nyc_output", "__MACOSX"
    );

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private final ProjectRepository projectRepository;
    private final RepositorySourceRepository repoSourceRepository;
    private final EnvironmentConfigRepository envConfigRepository;
    private final RepositoryAnalyzer repositoryAnalyzer;
    private final FeatureParserService featureParserService;
    private final TestScenarioRepository scenarioRepository;
    private final FeatureSpecificationRepository specRepository;
    private final GitHubRepositoryFetcher gitHubFetcher;
    private final TransactionTemplate transactionTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${autoqa.storage.uploads-path}")
    private String uploadsPath;

    @Value("${autoqa.storage.workspaces-path}")
    private String workspacesPath;

    @Value("${autoqa.limits.max-upload-size-mb:1024}")
    private long maxUploadSizeMb;

    public ProjectService(ProjectRepository projectRepository,
                          RepositorySourceRepository repoSourceRepository,
                          EnvironmentConfigRepository envConfigRepository,
                          RepositoryAnalyzer repositoryAnalyzer,
                          FeatureParserService featureParserService,
                          TestScenarioRepository scenarioRepository,
                          FeatureSpecificationRepository specRepository,
                          GitHubRepositoryFetcher gitHubFetcher,
                          TransactionTemplate transactionTemplate) {
        this.projectRepository = projectRepository;
        this.repoSourceRepository = repoSourceRepository;
        this.envConfigRepository = envConfigRepository;
        this.repositoryAnalyzer = repositoryAnalyzer;
        this.featureParserService = featureParserService;
        this.scenarioRepository = scenarioRepository;
        this.specRepository = specRepository;
        this.gitHubFetcher = gitHubFetcher;
        this.transactionTemplate = transactionTemplate;
    }

    @Transactional
    public ProjectResponse createProject(CreateProjectRequest request, User user) {
        Project project = new Project();
        project.setUser(user);
        project.setName(request.name());
        project.setDescription(request.description());
        project = projectRepository.save(project);
        return toResponse(project, null, null);
    }

    public List<ProjectResponse> listProjects(UUID userId) {
        List<Project> projects = projectRepository.findByUserIdOrderByCreatedAtDesc(userId);
        if (projects.isEmpty()) return List.of();

        List<UUID> ids = projects.stream().map(Project::getId).toList();
        Map<UUID, RepositorySource> latestRepo = new HashMap<>();
        for (RepositorySource r : repoSourceRepository.findByProjectIdInOrderByCreatedAtDesc(ids)) {
            latestRepo.putIfAbsent(r.getProject().getId(), r);
        }
        Map<UUID, EnvironmentConfiguration> envs = new HashMap<>();
        for (EnvironmentConfiguration e : envConfigRepository.findByProjectIdIn(ids)) {
            envs.put(e.getProject().getId(), e);
        }

        return projects.stream()
                .map(p -> toResponse(p, latestRepo.get(p.getId()), envs.get(p.getId())))
                .collect(Collectors.toList());
    }

    public long countProjects(UUID userId) {
        return projectRepository.countByUserId(userId);
    }

    public ProjectResponse getProject(UUID projectId, UUID userId) {
        Project project = projectRepository.findByIdAndUserId(projectId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found"));
        var repo = repoSourceRepository.findFirstByProjectIdOrderByCreatedAtDesc(projectId).orElse(null);
        var env = envConfigRepository.findByProjectId(projectId).orElse(null);
        return toResponse(project, repo, env);
    }

    public Project getProjectEntity(UUID projectId, UUID userId) {
        return projectRepository.findByIdAndUserId(projectId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found"));
    }

    public void verifyOwnership(UUID projectId, UUID userId) {
        if (projectRepository.findByIdAndUserId(projectId, userId).isEmpty()) {
            throw new ForbiddenException("You do not have access to this project");
        }
    }

    @Transactional
    public ProjectResponse uploadRepository(UUID projectId, UUID userId, MultipartFile file) throws IOException {
        Project project = getProjectEntity(projectId, userId);

        // Validate file
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase().endsWith(".zip")) {
            throw new BadRequestException("Only ZIP files are supported");
        }
        if (file.isEmpty()) {
            throw new BadRequestException("File is empty");
        }

        // Save uploaded file
        Path uploadPath = newArchivePath(projectId);
        file.transferTo(uploadPath);

        return ingestArchive(project, userId, uploadPath, "ZIP", filename, file.getSize());
    }

    public ProjectResponse importFromGitHub(UUID projectId, UUID userId, ImportGitHubRequest request) throws IOException {
        verifyOwnership(projectId, userId);
        GitHubRepositoryFetcher.GitHubRepoRef source = GitHubRepositoryFetcher.parse(request.url(), request.branch());
        Path archivePath = newArchivePath(projectId);

        // Download before opening a transaction so a slow download does not hold a database connection
        GitHubRepositoryFetcher.DownloadResult download = gitHubFetcher.download(
                source, request.accessToken(), archivePath, maxUploadSizeMb * 1024 * 1024);

        try {
            return transactionTemplate.execute(status -> {
                try {
                    Project project = getProjectEntity(projectId, userId);
                    return ingestArchive(project, userId, archivePath, "GITHUB",
                            source.webUrl(download.ref()), download.sizeBytes());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private Path newArchivePath(UUID projectId) throws IOException {
        Path uploadDir = Paths.get(uploadsPath, projectId.toString());
        Files.createDirectories(uploadDir);
        return uploadDir.resolve(UUID.randomUUID() + ".zip");
    }

    /** Extracts a repository archive into the project workspace, analyzes it and regenerates scenarios. */
    private ProjectResponse ingestArchive(Project project, UUID userId, Path archivePath, String sourceType,
                                          String displayName, long sizeBytes) throws IOException {
        UUID projectId = project.getId();

        // Extract safely
        Path extractDir = Paths.get(workspacesPath, projectId.toString());
        if (Files.exists(extractDir)) {
            deleteRecursive(extractDir);
        }
        Files.createDirectories(extractDir);

        extractZipSafely(archivePath, extractDir);

        // Find root directory (skip single top-level dir wrapping)
        Path effectiveRoot = findEffectiveRoot(extractDir);

        // Save repository source
        RepositorySource repoSource = new RepositorySource();
        repoSource.setProject(project);
        repoSource.setSourceType(sourceType);
        repoSource.setOriginalFilename(displayName);
        repoSource.setStoragePath(archivePath.toAbsolutePath().normalize().toString());
        repoSource.setExtractedPath(effectiveRoot.toAbsolutePath().normalize().toString());
        repoSource.setFileSizeBytes(sizeBytes);
        repoSource.setStatus("EXTRACTED");

        // Analyze repository
        try {
            RepositoryAnalyzer.AnalysisBundle bundle = repositoryAnalyzer.analyzeWithArchitecture(effectiveRoot);
            repoSource.setAnalysisResult(bundle.analysisJson());
            repoSource.setStatus("ANALYZED");

            // Auto-configure environment from analysis (reusing single-pass architecture detection)
            autoConfigureEnvironment(project, bundle.architecture());

            // Detect project type
            String projectType = repositoryAnalyzer.detectProjectType(effectiveRoot);
            project.setProjectType(projectType);
            projectRepository.save(project);

            // Auto-detect or generate project-specific test scenarios
            processTestScenarios(project, userId, effectiveRoot, projectType);

        } catch (Exception e) {
            log.error("Repository analysis failed for project {}", projectId, e);
            repoSource.setStatus("ANALYSIS_FAILED");
            repoSource.setErrorMessage("Analysis failed: " + e.getMessage());
        }

        repoSource = repoSourceRepository.save(repoSource);
        var env = envConfigRepository.findByProjectId(projectId).orElse(null);
        return toResponse(project, repoSource, env);
    }

    @Transactional
    public List<com.autoqa.testplan.entity.TestScenario> generateScenariosFromCodebase(UUID projectId, UUID userId) {
        Project project = getProjectEntity(projectId, userId);
        RepositorySource repoSource = repoSourceRepository.findFirstByProjectIdOrderByCreatedAtDesc(projectId)
                .orElseThrow(() -> new BadRequestException("No repository uploaded for project: " + projectId));

        Path rootPath = Paths.get(repoSource.getExtractedPath());
        if (!Files.exists(rootPath)) {
            throw new BadRequestException("Extracted repository path not found: " + rootPath);
        }

        try {
            RepositoryAnalyzer.AnalysisBundle bundle = repositoryAnalyzer.analyzeWithArchitecture(rootPath);
            repoSource.setAnalysisResult(bundle.analysisJson());
            repoSourceRepository.save(repoSource);

            var existingEnv = envConfigRepository.findByProjectId(projectId).orElse(null);
            String curInstall = existingEnv != null && existingEnv.getInstallCommand() != null ? existingEnv.getInstallCommand() : "";
            String curStartup = existingEnv != null && existingEnv.getStartupCommand() != null ? existingEnv.getStartupCommand() : "";
            boolean hasLegacyBrokenPython = (curInstall.contains("pip install") && !curInstall.contains("-m pip"))
                    || (curStartup.contains("python main.py") && !Files.exists(rootPath.resolve("main.py")) && !Files.exists(rootPath.resolve("backend/main.py")));
            boolean hasLegacyExpo = "npm start".equals(curStartup.trim())
                    && Files.exists(rootPath.resolve("package.json"))
                    && Files.readString(rootPath.resolve("package.json")).contains("\"expo\"");
            if (existingEnv == null || hasLegacyBrokenPython || hasLegacyExpo) {
                autoConfigureEnvironment(project, bundle.architecture());
            }
        } catch (IOException e) {
            log.warn("Could not refresh repository architecture for project {}", projectId, e);
        }

        String projectType = project.getProjectType() != null ? project.getProjectType() : repositoryAnalyzer.detectProjectType(rootPath);
        processTestScenarios(project, userId, rootPath, projectType);
        return scenarioRepository.findByProjectIdOrderByCreatedAt(projectId);
    }

    private void processTestScenarios(Project project, UUID userId, Path effectiveRoot, String projectType) {
        Optional<Path> featuresFile = findFeaturesFile(effectiveRoot);
        String filename = featuresFile.map(p -> p.getFileName().toString()).orElse("auto-detected-features.md");
        String content;
        try {
            content = featuresFile.isPresent() ? Files.readString(featuresFile.get())
                    : repositoryAnalyzer.generateFeatureSpecFromCodebase(effectiveRoot, projectType);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the repository feature specification", e);
        }
        // Executions reference the scenario used at run time; replacing a plan must not delete that history.
        specRepository.supersedeRepositoryPlan(project.getId(), filename);
        if (featuresFile.isEmpty() && content.isBlank()) {
            log.info("No source-backed smoke checks detected for project {}", project.getId());
        } else {
            featureParserService.parseAndStore(project.getId(), userId, content, filename, featuresFile.isEmpty());
        }
    }

    private Optional<Path> findFeaturesFile(Path rootPath) {
        List<String> candidateNames = List.of(
                "features.md", "feature.md", "specs.md", "spec.md",
                "test-plan.md", "tests.md", "specifications.md"
        );
        for (String name : candidateNames) {
            Path p = rootPath.resolve(name);
            if (Files.exists(p) && Files.isRegularFile(p)) {
                return Optional.of(p);
            }
        }

        for (String sub : List.of("docs", "specs", "tests", ".autoqa")) {
            Path subDir = rootPath.resolve(sub);
            if (Files.isDirectory(subDir)) {
                for (String name : candidateNames) {
                    Path p = subDir.resolve(name);
                    if (Files.exists(p) && Files.isRegularFile(p)) {
                        return Optional.of(p);
                    }
                }
            }
        }

        try (var stream = RepositoryAnalyzer.walkSkipping(rootPath, 3, SCAN_EXCLUDED_DIRS)) {
            var featureFile = stream
                    .filter(p -> p.toString().endsWith(".feature"))
                    .findFirst();
            if (featureFile.isPresent()) {
                return featureFile;
            }
        } catch (IOException ignored) {}

        return Optional.empty();
    }

    @Transactional
    public void deleteProject(UUID projectId, UUID userId) {
        Project project = getProjectEntity(projectId, userId);
        // test_executions/bug_findings reference scenarios/executions without CASCADE, so clear runs first
        entityManager.createNativeQuery("DELETE FROM bug_findings WHERE project_id = :pid")
                .setParameter("pid", projectId).executeUpdate();
        entityManager.createNativeQuery("DELETE FROM test_runs WHERE project_id = :pid")
                .setParameter("pid", projectId).executeUpdate();
        projectRepository.delete(project);
        projectRepository.flush();
        log.info("Deleted project {} from database", projectId);

        // Workspaces contain node_modules (tens of thousands of files), so remove them off the request thread
        List<Path> dirs = List.of(Paths.get(uploadsPath, projectId.toString()), Paths.get(workspacesPath, projectId.toString()));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Thread cleanup = new Thread(() -> {
                    for (Path dir : dirs) {
                        try {
                            if (Files.exists(dir)) deleteRecursive(dir);
                        } catch (IOException e) {
                            log.warn("Failed to remove directory {} for deleted project {}", dir, projectId, e);
                        }
                    }
                    log.info("Cleaned up files for deleted project {}", projectId);
                }, "project-cleanup-" + projectId);
                cleanup.setDaemon(true);
                cleanup.start();
            }
        });
    }

    @Transactional
    public ProjectResponse updateEnvironment(UUID projectId, UUID userId, UpdateEnvironmentRequest request) {
        Project project = getProjectEntity(projectId, userId);
        EnvironmentConfiguration config = envConfigRepository.findByProjectId(projectId)
                .orElseGet(() -> {
                    EnvironmentConfiguration c = new EnvironmentConfiguration();
                    c.setProject(project);
                    return c;
                });

        if (request.port() != null) {
            if (request.port() < 1 || request.port() > 65535) {
                throw new BadRequestException("Port must be between 1 and 65535");
            }
            config.setPort(request.port());
        }
        if (request.healthCheckPath() != null) {
            String hp = request.healthCheckPath().trim();
            if (!hp.startsWith("/") || hp.chars().anyMatch(Character::isWhitespace)) {
                throw new BadRequestException("Health check path must start with '/' and contain no whitespace");
            }
            config.setHealthCheckPath(hp);
        }
        if (request.environmentVariables() != null) {
            String envJson = request.environmentVariables().trim();
            if (!envJson.isEmpty()) {
                try {
                    if (!JSON_MAPPER.readTree(envJson).isObject()) {
                        throw new BadRequestException("Environment variables must be a JSON object");
                    }
                } catch (BadRequestException e) {
                    throw e;
                } catch (Exception e) {
                    throw new BadRequestException("Environment variables must be valid JSON");
                }
            }
            config.setEnvironmentVariables(envJson.isEmpty() ? null : envJson);
        }
        if (request.workingDirectory() != null) {
            String wd = request.workingDirectory().trim().replace('\\', '/');
            if (!wd.isEmpty()) {
                if (Paths.get(wd).isAbsolute() || wd.equals("..") || wd.startsWith("../") || wd.contains("/../") || wd.endsWith("/..")) {
                    throw new BadRequestException("Working directory must stay within the project workspace");
                }
            }
            config.setWorkingDirectory(wd.isEmpty() ? "." : wd);
        }
        if (request.startupTimeoutSeconds() != null) {
            if (request.startupTimeoutSeconds() < 5 || request.startupTimeoutSeconds() > 300) {
                throw new BadRequestException("Startup timeout must be between 5 and 300 seconds");
            }
            config.setStartupTimeoutSeconds(request.startupTimeoutSeconds());
        }
        if (request.startupCommand() != null) config.setStartupCommand(request.startupCommand());
        if (request.installCommand() != null) config.setInstallCommand(request.installCommand());

        envConfigRepository.save(config);

        var repo = repoSourceRepository.findFirstByProjectIdOrderByCreatedAtDesc(projectId).orElse(null);
        return toResponse(project, repo, config);
    }

    private void extractZipSafely(Path zipPath, Path destDir) throws IOException {
        long totalSize = 0;
        long entryCount = 0;
        Path destDirAbsolute = destDir.toAbsolutePath().normalize();

        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            byte[] buffer = new byte[65536];
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String entryName = entry.getName().replace('\\', '/');

                // Path traversal protection
                Path resolved = destDirAbsolute.resolve(entryName).normalize();
                if (!resolved.startsWith(destDirAbsolute)) {
                    throw new BadRequestException("Archive contains path traversal: " + entryName);
                }

                // Skip excluded directories
                if (shouldExclude(entryName)) {
                    continue;
                }

                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw new BadRequestException("Archive contains too many entries (max " + MAX_ENTRIES + ")");
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    if (resolved.getParent() != null) {
                        Files.createDirectories(resolved.getParent());
                    }
                    if (Files.isSymbolicLink(resolved)) {
                        throw new BadRequestException("Archive contains unsupported symbolic link: " + entryName);
                    }

                    // Enforce cumulative extracted size strictly from actual decompressed bytes
                    try (InputStream is = zipFile.getInputStream(entry);
                         OutputStream out = Files.newOutputStream(resolved)) {
                        int len;
                        while ((len = is.read(buffer)) > 0) {
                            totalSize += len;
                            if (totalSize > MAX_TOTAL_SIZE) {
                                throw new BadRequestException("Extracted archive exceeds maximum size limit");
                            }
                            out.write(buffer, 0, len);
                        }
                    }
                }
            }
        }
    }

    private boolean shouldExclude(String entryName) {
        String[] parts = entryName.split("/");
        for (String part : parts) {
            if (EXCLUDED_DIRS.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private Path findEffectiveRoot(Path extractDir) throws IOException {
        try (var stream = Files.list(extractDir)) {
            List<Path> children = stream
                    .filter(p -> !p.getFileName().toString().equals("__MACOSX") && !p.getFileName().toString().startsWith("."))
                    .toList();
            if (children.size() == 1 && Files.isDirectory(children.get(0))) {
                return children.get(0);
            }
        }
        return extractDir;
    }

    private void autoConfigureEnvironment(Project project, RepositoryAnalyzer.ArchitectureAnalysis arch) {
        EnvironmentConfiguration config = envConfigRepository.findByProjectId(project.getId())
                .orElseGet(() -> {
                    EnvironmentConfiguration c = new EnvironmentConfiguration();
                    c.setProject(project);
                    return c;
                });

        // Use deep architecture analysis to pick the optimal execution profile
        if (arch != null && arch.recommendedProfile != null) {
            RepositoryAnalyzer.ExecutionProfile prof = arch.recommendedProfile;
            config.setWorkingDirectory(prof.workingDirectory);
            config.setInstallCommand(prof.installCommand);
            config.setStartupCommand(prof.startupCommand);
            config.setPort(prof.port);
            config.setHealthCheckPath(prof.healthCheckPath);
            config.setStartupTimeoutSeconds(60);
            log.info("Auto-configured environment for project {} with profile '{}' (port: {}, startup: '{}')",
                    project.getId(), prof.name, prof.port, prof.startupCommand);
        } else {
            config.setWorkingDirectory(".");
            config.setInstallCommand("npm install");
            config.setStartupCommand("npm start");
            config.setPort(3000);
            config.setHealthCheckPath("/");
            config.setStartupTimeoutSeconds(60);
        }

        envConfigRepository.save(config);
    }

    private void deleteRecursive(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var stream = Files.walk(path)) {
                stream.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                        });
            }
        }
    }

    private ProjectResponse toResponse(Project p, RepositorySource repo, EnvironmentConfiguration env) {
        ProjectResponse.RepositoryInfo repoInfo = repo != null ?
                new ProjectResponse.RepositoryInfo(
                        repo.getId(), repo.getSourceType(), repo.getOriginalFilename(),
                        repo.getStatus(), repo.getAnalysisResult()
                ) : null;

        ProjectResponse.EnvironmentInfo envInfo = env != null ?
                new ProjectResponse.EnvironmentInfo(
                        env.getId(), env.getStartupCommand(), env.getInstallCommand(),
                        env.getPort(), env.getHealthCheckPath(), env.getStartupTimeoutSeconds()
                ) : null;

        return new ProjectResponse(
                p.getId(), p.getName(), p.getDescription(), p.getProjectType(),
                p.getStatus(), repoInfo, envInfo, p.getCreatedAt(), p.getUpdatedAt()
        );
    }
}
