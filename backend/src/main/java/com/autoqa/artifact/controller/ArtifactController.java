package com.autoqa.artifact.controller;

import com.autoqa.auth.entity.User;
import com.autoqa.common.exception.BadRequestException;
import com.autoqa.common.exception.ForbiddenException;
import com.autoqa.common.exception.ResourceNotFoundException;
import com.autoqa.execution.entity.TestRun;
import com.autoqa.execution.repository.TestRunRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/artifacts")
public class ArtifactController {

    private static final Pattern SAFE_FILENAME = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".png", ".jpg", ".jpeg", ".webp", ".json", ".log", ".txt");

    private final TestRunRepository testRunRepository;

    @Value("${autoqa.storage.artifacts-path}")
    private String artifactsPath;

    public ArtifactController(TestRunRepository testRunRepository) {
        this.testRunRepository = testRunRepository;
    }

    @GetMapping("/{runId}/{filename:.+}")
    @Transactional(readOnly = true)
    public ResponseEntity<Resource> getArtifact(
            @PathVariable String runId,
            @PathVariable String filename,
            @AuthenticationPrincipal User user) {

        if (user == null) {
            throw new ForbiddenException("Authentication required to access artifacts");
        }

        UUID runUuid;
        try {
            runUuid = UUID.fromString(runId);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid runId");
        }

        if (filename == null || !SAFE_FILENAME.matcher(filename).matches() || filename.contains("..")) {
            throw new BadRequestException("Invalid filename");
        }
        String lowerName = filename.toLowerCase(Locale.ROOT);
        if (ALLOWED_EXTENSIONS.stream().noneMatch(lowerName::endsWith)) {
            throw new BadRequestException("Unsupported artifact file type");
        }

        TestRun run = testRunRepository.findById(runUuid)
                .orElseThrow(() -> new ResourceNotFoundException("Test run not found"));
        if (!run.getProject().getUser().getId().equals(user.getId())) {
            throw new ForbiddenException("You do not have access to this artifact");
        }

        List<Path> candidateBases = new ArrayList<>();
        if (artifactsPath != null && !artifactsPath.isBlank()) {
            candidateBases.add(Paths.get(artifactsPath));
        }
        try {
            Path current = Paths.get(System.getProperty("user.dir"));
            candidateBases.add(current.resolve("data/artifacts"));
            candidateBases.add(current.resolve("../data/artifacts"));
            candidateBases.add(current.resolve("worker/data/artifacts"));
            candidateBases.add(current.resolve("backend/data/artifacts"));
            if (current.getParent() != null) {
                candidateBases.add(current.getParent().resolve("data/artifacts"));
                candidateBases.add(current.getParent().resolve("worker/data/artifacts"));
                candidateBases.add(current.getParent().resolve("backend/data/artifacts"));
            }
        } catch (Exception ignored) {}

        Path foundPath = null;
        String safeRunDir = runUuid.toString();
        for (Path base : candidateBases) {
            if (!Files.isDirectory(base)) continue;
            try {
                Path realBase = base.toRealPath();
                Path candidate = realBase.resolve(safeRunDir).resolve(filename);
                if (!Files.isRegularFile(candidate)) continue;
                Path realFile = candidate.toRealPath();
                if (!realFile.startsWith(realBase.resolve(safeRunDir))) {
                    continue;
                }
                foundPath = realFile;
                break;
            } catch (IOException ignored) {}
        }

        if (foundPath == null) {
            throw new ResourceNotFoundException("Artifact not found: " + filename);
        }

        Resource resource = new FileSystemResource(foundPath);
        String contentType = "application/octet-stream";
        if (lowerName.endsWith(".png")) contentType = "image/png";
        else if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) contentType = "image/jpeg";
        else if (lowerName.endsWith(".webp")) contentType = "image/webp";
        else if (lowerName.endsWith(".json")) contentType = "application/json";
        else if (lowerName.endsWith(".log") || lowerName.endsWith(".txt")) contentType = "text/plain";

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff")
                .body(resource);
    }
}
