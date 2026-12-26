package com.github.igniteprchecker.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Applies {@link AuthInterceptor} to the endpoints that require a logged-in user, and {@link LiveTokenGuard} to the
 * actions that must not run on a token TeamCity has since revoked.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    /**
     * What {@link LiveTokenGuard} checks before: GitHub link and unlink, the options, ending other logins, Post to
     * JIRA, Post to PR, restart, update, flush. The guard checks only a POST, so the visa row the page reads asks
     * TeamCity nothing. The previews of a visa and of a PR comment are GETs under the login guard alone: they post
     * nothing, and show the user's own text.
     */
    static final String[] LIVE_TOKEN_ACTIONS = {"/api/github/link", "/api/github/unlink", "/api/auto-visa-all",
        "/api/logins/end", "/api/logins/end-others", "/api/visa", "/api/client/visa", "/api/pr-comment",
        "/api/client/pr-comment", "/api/restart", "/api/update", "/api/flush-caches"};

    private final AuthInterceptor auth;

    private final LiveTokenGuard live;

    public WebConfig(AuthInterceptor auth, LiveTokenGuard live) {
        this.auth = auth;
        this.live = live;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        live.guard(auth);
        registry.addInterceptor(live).addPathPatterns(LIVE_TOKEN_ACTIONS);
        registry.addInterceptor(auth)
            .addPathPatterns("/api/analyze", "/api/refresh", "/api/trigger",
                "/api/rerun-suite", "/api/rerun-suites", "/api/rerun-suites/check", "/api/runs", "/api/cancel-all", "/api/update", "/api/restart", "/api/users", "/api/github-token", "/api/github/link", "/api/github/unlink", "/api/visa", "/api/auto-visa-all", "/api/test-details",
                "/api/flush-caches", "/api/delta", "/api/causes", "/api/progress", "/api/pending",
                "/api/settling", "/api/logins", "/api/logins/end", "/api/logins/end-others");
        registry.addInterceptor(auth).addPathPatterns("/api/pr-tests", "/api/pr-title", "/api/pr-baseline", "/api/pr-comment",
            "/api/verdict/baseline", "/api/verdict/compare");
        registry.addInterceptor(auth).addPathPatterns("/api/visa/preview", "/api/pr-comment/preview",
            "/api/client/visa/preview", "/api/client/pr-comment/preview");
        registry.addInterceptor(auth).addPathPatterns("/api/journal");
        registry.addInterceptor(auth).addPathPatterns("/api/token-expiry");
        registry.addInterceptor(auth).addPathPatterns("/api/language");
        registry.addInterceptor(auth).addPathPatterns("/api/your-prs");
        registry.addInterceptor(auth).addPathPatterns("/api/master-suite");
        registry.addInterceptor(auth).addPathPatterns("/api/client/your-prs", "/api/client/analyze",
            "/api/client/refresh", "/api/client/runs", "/api/client/trigger", "/api/client/cancel-all",
            "/api/client/settling", "/api/client/visa", "/api/client/pr-title", "/api/client/pr-comment");
    }
}
