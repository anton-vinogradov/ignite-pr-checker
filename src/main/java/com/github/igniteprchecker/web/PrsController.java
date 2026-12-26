package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.Caveats;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrSummary;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.tc.TcClient;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the open-PR list for the navigation pane, enriched with each PR's last-known blocker count, how its
 * verdict stands against the PR's current head, and the step its run under way is at. Who triggered a PR's run is a
 * TeamCity username, so only signed-in viewers get it. The tabs Mine and Involved list the PRs of the user's linked
 * GitHub account, see {@link YourPrs}.
 */
@RestController
@RequestMapping("/api")
public class PrsController {
    private final GithubClient github;
    private final BlockerAnalyzer analyzer;
    private final AuthInterceptor auth;

    private final YourPrs yours;

    private final StandingVisas visas;

    private final PublicVerdicts published;

    public PrsController(GithubClient github, BlockerAnalyzer analyzer, AuthInterceptor auth, YourPrs yours,
        StandingVisas visas, PublicVerdicts published) {
        this.github = github;
        this.analyzer = analyzer;
        this.auth = auth;
        this.yours = yours;
        this.visas = visas;
        this.published = published;
    }

    @GetMapping("/prs")
    public List<PrSummary> prs(HttpServletRequest req) {
        boolean signedIn = auth.signedIn(req).isPresent();

        if (!signedIn && !published.supports("ignite"))
            return List.of();

        return github.openPrs().stream().map(p -> listed(p, signedIn)).toList();
    }

    /**
     * The step of each PR with a run under way, as {@link #prs} lists it. An open page asks every minute, so that its
     * rows follow their runs: the answer comes from the checker's memory, and neither GitHub nor TeamCity is asked.
     */
    @GetMapping("/run-steps")
    public Map<Integer, PrSummary.RunStep> runSteps(HttpServletRequest req) {
        return published.supports("ignite") || auth.signedIn(req).isPresent() ? visas.runSteps() : Map.of();
    }

    /** The PRs of the tabs Mine and Involved, badged as {@link #prs} badges them. */
    @GetMapping("/your-prs")
    public YourPrs.Lists yourPrs(@RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        YourPrs.Lists found = yours.of(username);

        return new YourPrs.Lists(found.login(), badged(found.mine()), badged(found.involved()), found.problem());
    }

    private List<PrSummary> badged(List<PrSummary> prs) {
        return prs == null ? null : prs.stream().map(p -> listed(p, true)).toList();
    }

    private PrSummary listed(PrSummary p, boolean signedIn) {
        String triggeredBy = signedIn ? analyzer.triggeredBy(p.number()) : null;
        Caveats.Glance g = onTarget(p, analyzer.glance(p.number()));
        Caveats.Glance pub = published != null && published.supports("ignite")
            ? onTarget(p, publishedGlance(published, "ignite", p.number())) : null;
        if (g == null)
            g = pub;
        else if (pub != null && !pub.covered() && g.covered()
            && g.revision() != null && g.revision().equalsIgnoreCase(pub.revision()))
            g = new Caveats.Glance(g.blockers(), g.watch(), false, g.revision(), g.targetBranch());

        return badge(p, triggeredBy, g, visas.runStep(p.number()).orElse(null));
    }

    private static Caveats.Glance onTarget(PrSummary pr, Caveats.Glance g) {
        if (g == null || pr.targetBranch() == null)
            return null;
        if (pr.targetBranch().equals(g.targetBranch()))
            return g;

        // Historical reports without a target were always computed against master.
        return TcClient.isMaster(pr.targetBranch()) && (g.targetBranch() == null || TcClient.isMaster(g.targetBranch()))
            ? g : null;
    }

    /** The public report can outlive the analysis cache. Compare its tested revision with the listed head, too. */
    static Caveats.Glance publishedGlance(PublicVerdicts published, String project, int pr) {
        return published.find(project, pr, null, null).map(r -> new Caveats.Glance(r.blockers().size(),
            r.watch().size(),
            !r.incomplete() && r.standing() == Caveats.Standing.CLEAN
                && (r.suiteCheck() == null || r.suiteCheck().state() != AbandonedTests.State.CLASSES_FOUND),
            r.revision(), r.targetBranch())).orElse(null);
    }

    static PrSummary badge(PrSummary p, String triggeredBy, Caveats.Glance g, PrSummary.RunStep run) {
        if (g == null)
            return new PrSummary(p.number(), p.title(), p.url(), triggeredBy, null, null, p.headSha(), null, run,
                p.targetBranch());

        Caveats.Standing s = g.against(p.headSha());

        return new PrSummary(p.number(), p.title(), p.url(), triggeredBy, g.blockers(), s == Caveats.Standing.CLEAN,
            p.headSha(), s.name(), run, p.targetBranch());
    }
}
