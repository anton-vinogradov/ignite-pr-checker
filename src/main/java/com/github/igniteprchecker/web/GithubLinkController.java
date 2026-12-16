package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.jira.SettingsJournal;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.session.SessionCodec;
import com.github.igniteprchecker.tc.TcClient;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Links a user's GitHub account through the checker's OAuth App: PR commands take a comment for the user's command only
 * when it comes from that account, and the verdict comments mention it. The page asks for a link, and the browser goes
 * to GitHub with a one-time state the checker keeps for that session. GitHub sends the browser back to
 * {@link GithubClient#LINK_CALLBACK} with the state and a code. The account the code names is linked only to the
 * session the state was made for, within {@link #STATE_TTL}, once: a link begun in someone else's session, or a code of
 * someone else's account sent to this user, links nothing. Each answer of the callback is a redirect to the page, which
 * says how it went by {@code github}.
 */
@RestController
public class GithubLinkController {
    private static final Logger log = LoggerFactory.getLogger(GithubLinkController.class);

    /** How long a link may take at GitHub, from the click on Link GitHub to the callback. */
    static final Duration STATE_TTL = Duration.ofMinutes(10);

    private final GithubClient github;

    private final StandingVisas standing;

    private final AuthInterceptor auth;

    private final ThinClients projects;

    private final TcClient tc;

    private final Warmer warmer;

    private final LongSupplier clock;

    /** The links under way by their state, at most one per login. */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    private final SecureRandom random = new SecureRandom();

    @Autowired
    public GithubLinkController(GithubClient github, StandingVisas standing, AuthInterceptor auth,
        ThinClients projects, TcClient tc, Warmer warmer) {
        this(github, standing, auth, projects, tc, warmer, System::currentTimeMillis);
    }

    public GithubLinkController(GithubClient github, StandingVisas standing, AuthInterceptor auth,
        ThinClients projects) {
        this(github, standing, auth, projects, null, null, System::currentTimeMillis);
    }

    GithubLinkController(GithubClient github, StandingVisas standing, AuthInterceptor auth, ThinClients projects,
        LongSupplier clock) {
        this(github, standing, auth, projects, null, null, clock);
    }

    GithubLinkController(GithubClient github, StandingVisas standing, AuthInterceptor auth, ThinClients projects,
        TcClient tc, Warmer warmer, LongSupplier clock) {
        this.github = github;
        this.standing = standing;
        this.auth = auth;
        this.projects = projects;
        this.tc = tc;
        this.warmer = warmer;
        this.clock = clock;
    }

    /** Guests and users without a verified GitHub identity see only the project total. */
    @GetMapping("/api/github/star")
    public GithubClient.Star star(HttpServletRequest req) {
        long id = auth.signedIn(req).map(s -> standing.provenGhId(s.username())).orElse(0L);

        return github.star(id);
    }

    /**
     * Starts a link: answers with the GitHub address the page sends the browser to. {@code tz}, the browser's time
     * zone, project key {@code repo}, and {@code pr}, the PR the page shows, come back with the user. A 409 when
     * the checker has no GitHub account to answer commands from, or users cannot link accounts through it ({@link
     * GithubClient#linksAccounts}).
     */
    @PostMapping("/api/github/link")
    public ResponseEntity<?> link(@RequestParam(required = false) String tz,
        @RequestParam(required = false) Integer pr,
        @RequestParam String repo,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String tcToken,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username,
        @RequestAttribute(name = AuthInterceptor.LOGIN_ATTR, required = false) String login) {
        String project = "ignite".equals(repo) ? "ignite" : projects.require(repo).key();
        if (!github.writes())
            return ResponseEntity.status(409).body(Map.of("error", "PR commands are "
                + StandingVisas.Refusal.UNAVAILABLE.error()));
        if (!github.linksAccounts())
            return ResponseEntity.status(409).body(Map.of("error", "Link GitHub is not set up on this checker"));

        long now = clock.getAsLong();
        String session = sessionKey(username, tcToken);
        pending.values().removeIf(p -> p.replaces(session, login) || p.expired(now));
        String state = newState();
        boolean shown = pr != null && pr > 0;
        pending.put(state, new Pending(session, login, tz, shown ? pr : null, project, now));

        return ResponseEntity.ok(Map.of("url", github.authorizeUri(state).toString()));
    }

    ResponseEntity<?> link(String tz, Integer pr, String repo, String tcToken, String username) {
        return link(tz, pr, repo, tcToken, username, null);
    }

    /**
     * Where GitHub sends the user back, with the {@code state} of the link and a {@code code}, or an {@code error}
     * when the user did not authorize the app. Not behind the login guard: a missing session must also end on the
     * page, which then asks to log in.
     */
    @GetMapping(GithubClient.LINK_CALLBACK)
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
        @RequestParam(required = false) String state,
        @RequestParam(required = false) String error,
        HttpServletRequest req) {
        Pending asked = state == null ? null : pending.remove(state);
        Optional<SessionCodec.Session> session = auth.signedIn(req);
        if (session.isEmpty())
            return back("signin", null);
        String login = auth.loginId(session.get());
        if (asked == null || asked.expired(clock.getAsLong())
            || !asked.matches(sessionKey(session.get().username(), session.get().token()), login))
            return back("expired", null);
        if ("access_denied".equals(error))
            return back("denied", asked);
        if (error != null || code == null || code.isBlank()) {
            log.warn("GitHub sent {} back without a code for a GitHub account link: {}", session.get().username(),
                error == null || !error.matches("[a-z_]{1,64}") ? "no error named" : error);

            return back("failed", asked);
        }
        if (tc != null && warmer != null && LiveTokenGuard.refusedNow(tc, warmer, session.get().token()))
            return back("signin", null);

        Optional<GithubClient.GhUser> who;
        try {
            who = github.oauthUser(code);
        }
        catch (RuntimeException e) {
            log.warn("GitHub could not name the account {} links: {}", session.get().username(), e.toString());

            return back("failed", asked);
        }
        if (who.isEmpty())
            return back("failed", asked);

        String linked = standing.linkGhLogin(session.get().username(), session.get().token(), who.get(), asked.tz(),
            SettingsJournal.By.of(login, AuthInterceptor.browser(req)));

        return back("ok".equals(linked) ? "linked" : linked, asked);
    }

    /** Forgets the user's GitHub account; answers with the whole settings state. */
    @PostMapping("/api/github/unlink")
    public StandingVisas.Settings unlink(@RequestAttribute(AuthInterceptor.USER_ATTR) String username,
        HttpServletRequest req) {
        standing.unlinkGhLogin(username, AuthInterceptor.by(req));

        return standing.settings(username);
    }

    /** The settings page, told how the link went, with the project and PR the user can return to. */
    private static ResponseEntity<Void> back(String outcome, Pending asked) {
        String project = asked == null ? "ignite" : asked.project();
        String pr = asked == null || asked.pr() == null ? "" : "pr=" + asked.pr() + "&";

        return ResponseEntity.status(HttpStatus.FOUND)
            .location(URI.create("/settings?repo=" + project + "&" + pr + "github=" + outcome)).build();
    }

    private String newState() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);

        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * The session a link belongs to: its user and TeamCity token, which a renewed cookie keeps. The token is kept
     * hashed, as nothing here needs it.
     */
    private static String sessionKey(String username, String tcToken) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(tcToken.getBytes(StandardCharsets.UTF_8));

            return username + ":" + HexFormat.of().formatHex(hash);
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A link under way: whose session and browser login began it, the browser's time zone, the project and PR the page
     * showed, and when.
     */
    private record Pending(String session, String login, String tz, Integer pr, String project, long at) {
        boolean expired(long now) {
            return now - at > STATE_TTL.toMillis();
        }

        boolean matches(String callbackSession, String callbackLogin) {
            return session.equals(callbackSession) && (login == null || login.equals(callbackLogin));
        }

        boolean replaces(String nextSession, String nextLogin) {
            return session.equals(nextSession) && Objects.equals(login, nextLogin);
        }
    }
}
