package com.github.igniteprchecker.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

/**
 * Browser hardening headers on every response. Set here rather than in the reverse proxy: more than one
 * site in front of the app proxies to it, and a header added to only one of them is easy to miss.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityHeadersFilter extends OncePerRequestFilter {
    /**
     * Scripts and XHR/fetch only from the app's own origin: markup that slips past {@code esc()} (a PR title, a test
     * name) cannot run an inline handler or script or exfiltrate data in a committer's session.
     */
    static final String CSP = "script-src 'self'; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; "
        + "base-uri 'none'; form-action 'self'";

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
        throws ServletException, IOException {
        res.setHeader("Content-Security-Policy", CSP);
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Referrer-Policy", "same-origin");
        if (apiRequest(req))
            res.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        chain.doFilter(req, res);
    }

    private static boolean apiRequest(HttpServletRequest req) {
        String uri = req.getRequestURI();
        if (uri == null)
            return false;

        String context = req.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context))
            uri = uri.substring(context.length());

        List<String> segments = new ArrayList<>();
        for (String raw : uri.split("/")) {
            int semi = raw.indexOf(';');
            String part = semi >= 0 ? raw.substring(0, semi) : raw;
            if (part.isEmpty())
                continue;
            String decoded;
            try {
                decoded = UriUtils.decode(part, StandardCharsets.UTF_8);
            }
            catch (IllegalArgumentException e) {
                return false;
            }
            if (".".equals(decoded))
                continue;
            if ("..".equals(decoded)) {
                if (!segments.isEmpty())
                    segments.remove(segments.size() - 1);
                continue;
            }
            segments.add(decoded);
        }

        return !segments.isEmpty() && "api".equalsIgnoreCase(segments.get(0));
    }
}
