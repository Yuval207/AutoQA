package com.autoqa.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ImportGitHubRequest(
        @NotBlank(message = "GitHub repository URL is required")
        @Size(max = 500, message = "URL must be at most 500 characters")
        String url,

        @Size(max = 255, message = "Branch must be at most 255 characters")
        String branch,

        @Size(max = 255, message = "Access token must be at most 255 characters")
        String accessToken
) {
    @Override
    public String toString() {
        // Never let the token end up in logs
        return "ImportGitHubRequest[url=" + url + ", branch=" + branch
                + ", accessToken=" + (accessToken == null || accessToken.isBlank() ? "none" : "***") + "]";
    }
}
