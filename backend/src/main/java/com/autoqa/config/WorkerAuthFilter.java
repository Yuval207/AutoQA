package com.autoqa.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Authenticates internal worker calls to {@code /api/worker/**} using a shared secret header.
 */
@Component
public class WorkerAuthFilter extends OncePerRequestFilter {

    private static final String HEADER_NAME = "X-Worker-Secret";

    private final byte[] expectedSecret;

    public WorkerAuthFilter(@Value("${autoqa.worker.secret:dev-worker-secret-change-in-production}") String workerSecret) {
        this.expectedSecret = workerSecret.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path != null && path.startsWith("/api/worker/")) {
            String provided = request.getHeader(HEADER_NAME);
            byte[] providedBytes = provided == null ? new byte[0] : provided.getBytes(StandardCharsets.UTF_8);
            if (provided == null || !MessageDigest.isEqual(expectedSecret, providedBytes)) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json");
                response.getWriter().write("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"Invalid or missing worker secret\"}");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
