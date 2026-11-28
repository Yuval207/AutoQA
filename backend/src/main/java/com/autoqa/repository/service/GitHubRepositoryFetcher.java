package com.autoqa.repository.service;

import com.autoqa.common.exception.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads a snapshot of a github.com repository as a ZIP archive so it can go through the same
 * extraction and analysis pipeline as an uploaded archive. Requests only ever go to GitHub hosts.
 */
@Service
public class GitHubRepositoryFetcher {

    private static final Logger log = LoggerFactory.getLogger(GitHubRepositoryFetcher.class);

    /** Git resolves HEAD to the repository's default branch, and GitHub's archive endpoints accept it. */
    public static final String DEFAULT_REF = "HEAD";

    private static final String CODELOAD_HOST = "codeload.github.com";
    private static final Pattern WEB_URL = Pattern.compile(
            "^(?:https?://)?(?:www\\.)?github\\.com/([^/]+)/([^/]+)(?:/(.*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SSH_URL = Pattern.compile(
            "^git@github\\.com:([^/]+)/([^/]+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,38}");
    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9._/-]{1,255}");
    private static final int MAX_REF_CANDIDATES = 6;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    /**
     * A repository and the refs to try, most specific first. A link such as {@code /tree/feature/login/src}
     * is ambiguous because branch names may contain '/', so each leading part of it is a candidate.
     */
    public record GitHubRepoRef(String owner, String repo, List<String> refCandidates) {
        /** Canonical link to the repository (and ref), safe to store and display. */
        public String webUrl(String ref) {
            String base = "https://github.com/" + owner + "/" + repo;
            return ref == null || DEFAULT_REF.equals(ref) ? base : base + "/tree/" + ref;
        }
    }

    public record DownloadResult(String ref, long sizeBytes) {}

    /**
     * Parses links like {@code https://github.com/owner/repo}, {@code .../repo.git}, {@code .../tree/<branch>}
     * and {@code git@github.com:owner/repo.git}. An explicit {@code branch} takes precedence over the link.
     */
    public static GitHubRepoRef parse(String url, String branch) {
        String value = url == null ? "" : url.trim().replaceFirst("[?#].*$", "");
        String owner;
        String repo;
        String rest = null;
        Matcher m = SSH_URL.matcher(value);
        if (m.matches()) {
            owner = m.group(1);
            repo = m.group(2);
        } else if ((m = WEB_URL.matcher(value)).matches()) {
            owner = m.group(1);
            repo = m.group(2);
            rest = m.group(3);
        } else {
            throw new BadRequestException("Expected a GitHub repository link like https://github.com/owner/repo");
        }

        if (repo.toLowerCase(Locale.ROOT).endsWith(".git")) {
            repo = repo.substring(0, repo.length() - 4);
        }
        if (!OWNER.matcher(owner).matches() || !REPO.matcher(repo).matches() || repo.equals(".") || repo.equals("..")) {
            throw new BadRequestException("Not a valid GitHub repository link: " + value);
        }

        if (branch != null && !branch.isBlank()) {
            String ref = trimSlashes(branch.trim());
            if (!isValidRef(ref)) {
                throw new BadRequestException("Unsupported branch name: " + branch.trim());
            }
            return new GitHubRepoRef(owner, repo, List.of(ref));
        }

        List<String> candidates = new ArrayList<>();
        if (rest != null && (rest.startsWith("tree/") || rest.startsWith("blob/"))) {
            String refPath = trimSlashes(rest.substring(rest.indexOf('/') + 1));
            if (!refPath.isEmpty()) {
                String[] parts = refPath.split("/");
                for (int n = Math.min(parts.length, MAX_REF_CANDIDATES); n >= 1; n--) {
                    String candidate = String.join("/", Arrays.copyOfRange(parts, 0, n));
                    if (isValidRef(candidate)) {
                        candidates.add(candidate);
                    }
                }
                if (candidates.isEmpty()) {
                    throw new BadRequestException("Unsupported branch name in link: " + refPath);
                }
            }
        }
        if (candidates.isEmpty()) {
            candidates.add(DEFAULT_REF);
        }
        return new GitHubRepoRef(owner, repo, List.copyOf(candidates));
    }

    /**
     * Downloads the repository archive to {@code target}. Public repositories are fetched from codeload;
     * with an access token the GitHub API is used so private repositories work too. The token is only sent
     * to api.github.com and is never logged or stored.
     */
    public DownloadResult download(GitHubRepoRef source, String accessToken, Path target, long maxBytes) {
        String token = accessToken == null || accessToken.isBlank() ? null : accessToken.trim();
        List<String> refs = source.refCandidates();
        try {
            for (int i = 0; i < refs.size(); i++) {
                String ref = refs.get(i);
                HttpURLConnection conn = token == null ? openCodeload(source, ref) : openViaApi(source, ref, token);
                int status = conn.getResponseCode();
                if (status == HttpURLConnection.HTTP_OK) {
                    long size = copyWithLimit(conn, target, maxBytes);
                    log.info("Downloaded GitHub repository {} ({} bytes)", source.webUrl(ref), size);
                    return new DownloadResult(ref, size);
                }
                conn.disconnect();
                // The link may continue with a folder path after the branch name, so try a shorter ref
                if (status == HttpURLConnection.HTTP_NOT_FOUND && i < refs.size() - 1) {
                    continue;
                }
                throw failure(status, source, ref, token != null);
            }
            throw new IllegalStateException("No ref to download for " + source.webUrl(null));
        } catch (IOException e) {
            deleteQuietly(target);
            log.warn("Downloading GitHub repository {} failed", source.webUrl(null), e);
            throw new BadRequestException("Could not download the repository from GitHub: " + e.getMessage());
        } catch (RuntimeException e) {
            deleteQuietly(target);
            throw e;
        }
    }

    private HttpURLConnection openCodeload(GitHubRepoRef source, String ref) throws IOException {
        return open("https://" + CODELOAD_HOST + "/" + source.owner() + "/" + source.repo() + "/zip/" + ref, null);
    }

    private HttpURLConnection openViaApi(GitHubRepoRef source, String ref, String token) throws IOException {
        HttpURLConnection conn = open(
                "https://api.github.com/repos/" + source.owner() + "/" + source.repo() + "/zipball/" + ref, token);
        int status = conn.getResponseCode();
        if (status / 100 != 3) {
            return conn;
        }
        // The API redirects to a short-lived signed codeload URL, which must be fetched without the token
        String location = conn.getHeaderField("Location");
        conn.disconnect();
        URI next = location == null ? null : URI.create(location);
        if (next == null || !"https".equalsIgnoreCase(next.getScheme()) || !CODELOAD_HOST.equalsIgnoreCase(next.getHost())) {
            throw new BadRequestException("GitHub returned an unexpected download location");
        }
        return open(next.toString(), null);
    }

    private HttpURLConnection open(String url, String token) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", "AutoQA");
        if (token != null) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        }
        return conn;
    }

    private long copyWithLimit(HttpURLConnection conn, Path target, long maxBytes) throws IOException {
        try {
            if (conn.getContentLengthLong() > maxBytes) {
                throw tooLarge(maxBytes);
            }
            long total = 0;
            try (InputStream in = conn.getInputStream(); OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw tooLarge(maxBytes);
                    }
                    out.write(buffer, 0, read);
                }
            }
            return total;
        } finally {
            conn.disconnect();
        }
    }

    private static BadRequestException failure(int status, GitHubRepoRef source, String ref, boolean withToken) {
        String target = source.owner() + "/" + source.repo() + (DEFAULT_REF.equals(ref) ? "" : " (" + ref + ")");
        return switch (status) {
            case 401 -> new BadRequestException(
                    "GitHub rejected the access token. Check that it is valid and has not expired.");
            case 403, 429 -> new BadRequestException("GitHub refused to serve " + target
                    + " (rate limit or missing permission). Try again later"
                    + (withToken ? "." : " or provide an access token."));
            case 404 -> new BadRequestException(withToken
                    ? "Repository or branch not found, or the access token cannot read it: " + target
                    : "Repository or branch not found: " + target
                      + ". If the repository is private, provide a GitHub access token.");
            default -> new BadRequestException("GitHub returned HTTP " + status + " while downloading " + target);
        };
    }

    private static BadRequestException tooLarge(long maxBytes) {
        return new BadRequestException(
                "Repository archive exceeds the maximum size of " + (maxBytes / (1024 * 1024)) + " MB");
    }

    private static boolean isValidRef(String ref) {
        return REF.matcher(ref).matches() && !ref.startsWith("-") && !ref.startsWith("/")
                && !ref.endsWith("/") && !ref.contains("..") && !ref.contains("//");
    }

    private static String trimSlashes(String value) {
        return value.replaceAll("^/+|/+$", "");
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }
}
