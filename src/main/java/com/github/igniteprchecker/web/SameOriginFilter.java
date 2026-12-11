package com.github.igniteprchecker.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Enumeration;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a request that may change something when a page of another site sends it. The browser sends the session
 * cookie with such a request: SameSite=Lax lets a POST through from a host of the same site, and the second name the
 * checker answers to, v888764.hosted-by-vdsina.com, shares its site with every other host there. A form on such a page
 * could switch on the visitor's options, which then store the visitor's TeamCity and JIRA tokens. The browser names
 * where a request comes from in Sec-Fetch-Site; a browser too old for it sends Origin, compared with the origin the
 * request went to, as APP_PUBLIC_URL may be empty. A request with neither, as a script sends, goes through.
 *
 * <p>Every such request is checked, whatever its path: Tomcat and Spring take {@code /api;x/login} and
 * {@code /%61pi/login} for {@code /api/login}, so a check of the raw path would let them through.
 */
@Component
public class SameOriginFilter extends OncePerRequestFilter {
    static final String REFUSED = "{\"error\":\"Refused: this request came from a page of another site\"}";

    /** The methods that change nothing; the OAuth callback, a GET, comes from GitHub's page. */
    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return SAFE.contains(req.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
        throws ServletException, IOException {
        if (fromAnotherSite(req)) {
            res.setStatus(HttpServletResponse.SC_FORBIDDEN);
            res.setContentType("application/json");
            res.setCharacterEncoding("UTF-8");
            res.getWriter().write(REFUSED);

            return;
        }

        chain.doFilter(req, res);
    }

    private static boolean fromAnotherSite(HttpServletRequest req) {
        String site = req.getHeader("Sec-Fetch-Site");
        if (site != null)
            return !site.equals("same-origin") && !site.equals("none");

        String origin = req.getHeader("Origin");

        return origin != null && !origin.equalsIgnoreCase(targetOrigin(req));
    }

    /**
     * The origin the browser sent the request to, as the local proxy in front of the checker passes it on; null when
     * the request names no host. Forwarded headers count only from loopback, as {@link LoginThrottle#clientOf} checks.
     */
    private static String targetOrigin(HttpServletRequest req) {
        boolean proxied = LoginThrottle.loopback(req.getRemoteAddr());
        String scheme = proxied ? first(req.getHeaders("X-Forwarded-Proto"), req.getScheme()) : req.getScheme();
        String host = proxied ? first(req.getHeaders("X-Forwarded-Host"), req.getHeader("Host")) : req.getHeader("Host");
        if (host == null || host.isBlank())
            return null;

        return scheme + "://" + host.strip();
    }

    /** The first non-blank value across a proxy header's comma-separated entries, or {@code otherwise} without one. */
    private static String first(Enumeration<String> headers, String otherwise) {
        while (headers != null && headers.hasMoreElements()) {
            for (String part : headers.nextElement().split(",", -1)) {
                String trimmed = part.strip();
                if (!trimmed.isEmpty())
                    return trimmed;
            }
        }

        return otherwise;
    }
}
