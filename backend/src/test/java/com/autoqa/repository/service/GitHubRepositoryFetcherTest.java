package com.autoqa.repository.service;

import com.autoqa.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GitHubRepositoryFetcherTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "https://github.com/octo-org/my.app",
            "http://www.github.com/octo-org/my.app.git",
            "github.com/octo-org/my.app/",
            "https://github.com/octo-org/my.app?tab=readme-ov-file#setup",
            "git@github.com:octo-org/my.app.git",
            "https://github.com/octo-org/my.app/pulls",
    })
    void repositoryLinksUseDefaultBranch(String url) {
        var source = GitHubRepositoryFetcher.parse(url, null);

        assertEquals("octo-org", source.owner());
        assertEquals("my.app", source.repo());
        assertEquals(List.of("HEAD"), source.refCandidates());
        assertEquals("https://github.com/octo-org/my.app", source.webUrl("HEAD"));
    }

    @Test
    void branchLinkTriesLongestRefFirstBecauseBranchNamesMayContainSlashes() {
        var source = GitHubRepositoryFetcher.parse("https://github.com/octo/app/tree/feature/login/src", null);

        assertEquals(List.of("feature/login/src", "feature/login", "feature"), source.refCandidates());
        assertEquals("https://github.com/octo/app/tree/feature/login", source.webUrl("feature/login"));
    }

    @Test
    void explicitBranchOverridesLink() {
        var source = GitHubRepositoryFetcher.parse("https://github.com/octo/app/tree/main", " release/2.0 ");

        assertEquals(List.of("release/2.0"), source.refCandidates());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "https://gitlab.com/octo/app",
            "https://github.com.evil.example/octo/app",
            "https://evil.example/github.com/octo/app",
            "https://user:pass@github.com/octo/app",
            "https://github.com/octo",
            "https://github.com/octo/..",
            "https://github.com/-octo/app",
    })
    void rejectsLinksThatAreNotGitHubRepositories(String url) {
        assertThrows(BadRequestException.class, () -> GitHubRepositoryFetcher.parse(url, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../main", "-main", "main branch", "a//b"})
    void rejectsUnsafeBranchNames(String branch) {
        assertThrows(BadRequestException.class,
                () -> GitHubRepositoryFetcher.parse("https://github.com/octo/app", branch));
    }
}
