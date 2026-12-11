package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.FlakyStats;
import com.github.igniteprchecker.analysis.MasterSuites;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.config.AnalysisProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public, project-wide "fix master" queue: tests failing on master, ranked by flakiness, and the suites whose master
 * runs end without a test verdict (backs the "Master" page).
 */
@RestController
@RequestMapping("/api")
public class LeaderboardController {
    private final FlakyStats flaky;

    private final MasterSuites suites;

    private final AnalysisProperties analysis;

    private final PublicVerdicts published;

    private final AuthInterceptor auth;

    @Autowired
    public LeaderboardController(FlakyStats flaky, MasterSuites suites, AnalysisProperties analysis,
        PublicVerdicts published, AuthInterceptor auth) {
        this.flaky = flaky;
        this.suites = suites;
        this.analysis = analysis;
        this.published = published;
        this.auth = auth;
    }

    public LeaderboardController(FlakyStats flaky, MasterSuites suites, AnalysisProperties analysis) {
        this(flaky, suites, analysis, null, null);
    }

    /**
     * {@code tracked} lets the UI tell "nothing recorded yet" from a genuinely clean master; {@code muted} is how
     * many tracked tests are left out as muted, {@code prDays} how far back the PR counts go, and {@code window} how
     * many master runs a test's history holds at most. {@code limit} cuts the flaky and the always failing group of
     * {@code tests}, as a board of hundreds of tests is over a megabyte, unless the reader asked for the {@code whole}
     * one; the three group counts precede that limit. {@code causes} are those of the newly broken tests, which name
     * theirs by the commit of their first failure. {@code suites} are the suites with a problem run among their master
     * runs, whose letters {@code suiteKinds} names; {@code suiteChains} is how many master chains those runs were read
     * from, 0 while none was: no suite is then known to have reported its tests.
     */
    @GetMapping("/top-flaky")
    public Map<String, Object> topFlaky(@RequestParam(defaultValue = "30") int limit,
        @RequestParam(defaultValue = "false") boolean whole, HttpServletRequest req) {
        if (published != null && auth != null && !published.supports("ignite")
            && (req == null || auth.signedIn(req).isEmpty())) {
            return Map.ofEntries(
                Map.entry("tracked", 0),
                Map.entry("tests", List.of()),
                Map.entry("causes", List.of()),
                Map.entry("attentionCount", 0),
                Map.entry("flakyCount", 0),
                Map.entry("brokenCount", 0),
                Map.entry("muted", 0),
                Map.entry("prDays", FlakyStats.RETAIN_DAYS),
                Map.entry("window", analysis.historyDepth()),
                Map.entry("suites", List.of()),
                Map.entry("suiteKinds", MasterSuites.kinds()),
                Map.entry("suiteChains", 0));
        }

        FlakyStats.GroupSizes sizes = flaky.groupSizes();
        List<FlakyStats.TopFlaky> tests = flaky.top(whole ? Integer.MAX_VALUE : Math.min(Math.max(limit, 1), 100));

        return Map.ofEntries(
            Map.entry("tracked", flaky.trackedCount()),
            Map.entry("tests", tests),
            Map.entry("causes", flaky.causes(tests)),
            Map.entry("attentionCount", sizes.attention()),
            Map.entry("flakyCount", sizes.flaky()),
            Map.entry("brokenCount", sizes.broken()),
            Map.entry("muted", flaky.mutedCount()),
            Map.entry("prDays", FlakyStats.RETAIN_DAYS),
            Map.entry("window", analysis.historyDepth()),
            Map.entry("suites", suites.problemSuites()),
            Map.entry("suiteKinds", MasterSuites.kinds()),
            Map.entry("suiteChains", suites.chainsRead()));
    }

    public Map<String, Object> topFlaky(int limit, boolean whole) {
        return topFlaky(limit, whole, null);
    }
}
