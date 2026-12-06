package com.autoqa.repository.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class RepositoryAnalyzerTest {
    @TempDir
    Path root;

    @Test
    void skipsNodeModulesInStructureSummaryAndDetectsPortInServerJs() throws IOException {
        write("aaa.config.js", "module.exports = { rules: {} };");
        write("package.json", "{\"name\":\"demo-api\",\"dependencies\":{\"express\":\"^4.18.0\"},\"scripts\":{\"start\":\"node server.js\"}}");
        write("server.js", "const express = require('express');\nconst app = express();\nconst PORT = process.env.PORT || 4123;\napp.listen(PORT);\n");
        write("node_modules/some-pkg/index.js", "const PORT = 9999;");

        RepositoryAnalyzer analyzer = new RepositoryAnalyzer();
        RepositoryAnalyzer.AnalysisBundle bundle = analyzer.analyzeWithArchitecture(root);

        JsonNode tree = new ObjectMapper().readTree(bundle.analysisJson());
        assertThat(tree.get("structure").toString()).doesNotContain("node_modules");
        assertThat(bundle.architecture().services).hasSize(1);
        assertThat(bundle.architecture().services.get(0).port).isEqualTo(4123);
    }

    @Test
    void detectsNextJsAndFastApiFullstackSplitWithUvicornCommand() throws IOException {
        write("frontend/next.config.ts", "export default {};");
        write("frontend/package.json", "{\"name\":\"web\",\"dependencies\":{\"next\":\"15.0.0\"},\"scripts\":{\"dev\":\"next dev\"}}");
        write("backend/requirements.txt", "fastapi==0.103.2\nuvicorn==0.27.0\n");
        write("backend/app/main.py", "from fastapi import FastAPI\napp = FastAPI()\n");

        RepositoryAnalyzer analyzer = new RepositoryAnalyzer();
        RepositoryAnalyzer.ArchitectureAnalysis arch = analyzer.detectArchitecture(root);

        assertThat(arch.architecture).isEqualTo("FULLSTACK_SPLIT");
        assertThat(arch.recommendedProfile.port).isEqualTo(3000);
        assertThat(arch.recommendedProfile.installCommand)
                .contains("python3 -m venv .venv && .venv/bin/python -m pip install -r requirements.txt");
        assertThat(arch.recommendedProfile.startupCommand)
                .contains(".venv/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 8000")
                .contains("npm run dev");
    }

    private void write(String relPath, String content) throws IOException {
        Path p = root.resolve(relPath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }
}
