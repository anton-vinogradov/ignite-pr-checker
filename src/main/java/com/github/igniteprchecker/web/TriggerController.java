package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.IgnitePrRuns;
import com.github.igniteprchecker.github.RunAllBaseline;
import com.github.igniteprchecker.tc.QueuedBelowTopException;
import com.github.igniteprchecker.tc.RerunTracker;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.TcResponseException;
import com.github.igniteprchecker.tc.dto.TcModel;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Triggers builds for a PR on TeamCity (using the logged-in user's token) and lists current runs. */
@RestController
@RequestMapping("/api")
public class TriggerController {
    /** Why a RunAll was not queued on a PR with merge conflicts, and how to queue it all the same. */
    static final String CONFLICTS = "GitHub reports merge conflicts between this PR and its base branch. Resolve them"
        + " and run RunAll again, or press Run anyway to queue RunAll on the PR as it is";

    private final TcClient tc;
    private final IgnitePrRuns ignite;
    private final RerunTracker reruns;
    private final PrHeads heads;
    private final com.github.igniteprchecker.analysis.SuiteBaseline baseline;
    private final String runAllBuildType;
    private final PublicVerdicts published;
    private final AuthInterceptor auth;

    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg) {
        this(tc, reruns, heads, baseline, cfg, IgnitePrRuns.unpinned(tc));
    }

    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg, IgnitePrRuns ignite) {
        this(tc, reruns, heads, baseline, cfg, ignite, null, null);
    }

    @Autowired
    public TriggerController(TcClient tc, RerunTracker reruns, PrHeads heads,
        com.github.igniteprchecker.analysis.SuiteBaseline baseline, AnalysisProperties cfg, IgnitePrRuns ignite,
        PublicVerdicts published, AuthInterceptor auth) {
        this.tc = tc;
        this.ignite = ignite;
        this.reruns = reruns;
        this.heads = heads;
        this.baseline = baseline;
        this.runAllBuildType = cfg.runAllBuildType();
        this.published = published;
        this.auth = auth;
    }

    /**
     * Queue the whole RunAll chain. {@code top} puts it at the head of the queue; {@code replace} first
     * cancels the user's own RunAll chains of the PR, and a refusal to cancel queues nothing, so the
     * user never ends up with two chains. Queuing after the cancel can still fail, and then the answer
     * says the previous chain is gone. A PR that GitHub reports merge conflicts for gets 409 with {@code conflicts},
     * and nothing is cancelled or queued, unless {@code force}.
     */
    @PostMapping("/trigger")
    public ResponseEntity<?> trigger(@RequestParam int pr, @RequestParam(defaultValue = "false") boolean top,
        @RequestParam(defaultValue = "false") boolean replace, @RequestParam(defaultValue = "false") boolean force,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        if (!force && heads.conflicts(pr))
            return ResponseEntity.status(409).body(Map.of("error", CONFLICTS, "conflicts", true));

        GithubClient.PrTarget target;
        try {
            target = RunAllBaseline.require(tc, token, () -> heads.targetForRun(pr), null);
        }
        catch (RunAllBaseline e) {
            return ResponseEntity.status(e.httpStatus()).body(e.response());
        }
        IgnitePrRuns.Prepared prepared = ignite.prepareRunAll(pr, target);
        int replaced = replace
            ? tc.cancelOwnBuilds(token, pr, username, b -> runAllBuildType.equals(b.buildTypeId()))
            : 0;

        Map<String, Object> queued;
        try {
            queued = queued(pr, () -> ignite.queueRunAll(token, prepared, top));
        }
        catch (RuntimeException e) {
            if (replaced == 0)
                throw e;

            throw new ReplacementNotQueuedException(replaced, e);
        }

        return ResponseEntity.ok(Map.of("triggered", List.of(queued), "replaced", replaced));
    }

    /** Re-run a set of suites (comma-separated buildTypeIds) — backs the per-section Rerun buttons. */
    @PostMapping("/rerun-suites")
    public ResponseEntity<?> rerunSuites(@RequestParam int pr, @RequestParam String suites,
        @RequestParam(defaultValue = "false") boolean top,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        List<String> ids = java.util.Arrays.stream(suites.split(","))
            .map(String::trim).filter(s -> !s.isBlank()).distinct().toList();
        if (ids.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "no suites to re-run"));

        IgnitePrRuns.Prepared prepared = ignite.prepare(pr, ids);
        List<Map<String, Object>> triggered = ids.stream()
            .map(suite -> queued(pr, () -> ignite.queueOwnReplacingQueued(token, username, prepared, suite, top)))
            .toList();

        return ResponseEntity.ok(Map.of("triggered", triggered));
    }

    /** Re-run a single suite (buildType) for the PR — backs the per-suite Rerun buttons. */
    @PostMapping("/rerun-suite")
    public ResponseEntity<?> rerunSuite(@RequestParam int pr, @RequestParam String suite,
        @RequestParam(defaultValue = "false") boolean top,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        if (suite.isBlank())
            return ResponseEntity.badRequest().body(Map.of("error", "missing suite"));

        IgnitePrRuns.Prepared prepared = ignite.prepare(pr, List.of(suite));

        return ResponseEntity.ok(Map.of("triggered",
            List.of(queued(pr, () -> ignite.queueOwnReplacingQueued(token, username, prepared, suite, top)))));
    }

    /** Tool-triggered builds that are still queued/running (public on open instances; feeds the live suite chips). */
    @GetMapping("/reruns")
    public List<RerunTracker.ActiveRerun> reruns(HttpServletRequest req) {
        if (published != null && auth != null && !published.supports("ignite")
            && (req == null || auth.signedIn(req).isEmpty()))
            return List.of();

        return reruns.active();
    }

    private static final int MAX_BUILD_REVS = 2_000;

    /** A started build's revision never changes — cached once TeamCity names it, bounded for long uptime. */
    private final Map<Long, String> buildRevs = java.util.Collections.synchronizedMap(
        new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
                return size() > MAX_BUILD_REVS;
            }
        });

    /**
     * Builds people launched (RunAll and re-run suites) currently queued or running for the PR, each with
     * who started it ({@code by}), whether that is the viewer ({@code mine}), and whether it is a RunAll.
     */
    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam int pr,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        List<TcModel.Build> builds = tc.currentUserBuilds(token, pr);
        // Whether each RUNNING build is on the PR's current head: a run started before the latest
        // push tests older code, and that must be visible. Queued builds have no revision yet —
        // TeamCity resolves it at start, so they will pick up the head of that moment.
        String headSha = builds.stream().anyMatch(b -> "running".equalsIgnoreCase(b.state())) ? heads.of(pr) : null;

        // Seed the rerun tracker from what's actually live: recovers entries lost to a restart and
        // picks up builds triggered outside the tool (straight from the TeamCity UI).
        return builds.stream().map(b -> {
            Map<String, Object> m = brief(track(pr, b));
            String by = TcClient.starter(b);
            m.put("by", by == null ? "" : by);
            m.put("mine", username.equals(by));
            m.put("runAll", runAllBuildType.equals(b.buildTypeId()));
            // A running RunAll's own estimate lies in both directions: it ignores agent-queue wait
            // (underestimates a freshly queued chain) and inherits skewed duration history from
            // interrupted runs (a 9h estimate with 44 minutes of work left). The per-dependency
            // estimate knows both the queue and each suite's actual progress — prefer it whenever
            // it exists, and keep the composite's own value only as a fallback.
            if (runAllBuildType.equals(b.buildTypeId()) && "running".equalsIgnoreCase(b.state())) {
                long depBased = tc.chainRemainingSeconds(token, b.id(), baseline.durations(token));
                if (depBased >= 0)
                    m.put("leftSec", depBased);
            }
            if (headSha != null && "running".equalsIgnoreCase(b.state())) {
                String rev = buildRevs.get(b.id());
                if (rev == null) {
                    rev = tc.buildRevision(token, b.id()).orElse("");
                    if (!rev.isEmpty())
                        buildRevs.put(b.id(), rev);
                }
                if (!rev.isEmpty()) {
                    m.put("rev", rev.substring(0, Math.min(7, rev.length())));
                    m.put("onHead", rev.equals(headSha));
                }
            }
            return m;
        }).toList();
    }

    /**
     * Cancel the user's own builds (RunAll or re-run suite) queued or running for the PR: only those in
     * {@code ids} when given, the list the user confirmed, so a run queued meanwhile is not stopped
     * unseen. Other people's builds are never cancelled.
     */
    @PostMapping("/cancel-all")
    public ResponseEntity<?> cancelAll(@RequestParam int pr, @RequestParam(required = false) List<Long> ids,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token,
        @RequestAttribute(AuthInterceptor.USER_ATTR) String username) {
        return ResponseEntity.ok(Map.of("cancelled",
            tc.cancelOwnBuilds(token, pr, username, b -> ids == null || ids.contains(b.id()))));
    }

    /**
     * Queues a build and describes it for the page, tracked. {@code belowTop}: TeamCity queued it but did not move it to
     * the top of the queue, as asked; {@code topRefusal} is the HTTP status it answered with.
     */
    private Map<String, Object> queued(int pr, Supplier<TcModel.Build> trigger) {
        try {
            return brief(track(pr, trigger.get()));
        }
        catch (QueuedBelowTopException e) {
            Map<String, Object> m = brief(track(pr, e.build()));
            m.put("belowTop", true);
            m.put("topRefusal", e.status());

            return m;
        }
        catch (TcResponseException e) {
            if (e.getStatusCode().value() == 403)
                throw new QueueRefusedException(e);

            throw e;
        }
    }

    /** Registers a queued/running build with the rerun tracker, passing the build through. */
    private TcModel.Build track(int pr, TcModel.Build b) {
        reruns.record(pr, b);

        return b;
    }

    static Map<String, Object> brief(TcModel.Build b) {
        String name = b.buildType() != null && b.buildType().name() != null ? b.buildType().name() : "";
        TcModel.RunningInfo ri = b.runningInfo();
        long now = System.currentTimeMillis() / 1000;
        long finish = TcDates.epochSeconds(b.finishEstimate());
        long start = TcDates.epochSeconds(b.startEstimate());
        long left = ri != null && ri.estimatedTotalSeconds() != null && ri.elapsedSeconds() != null
            ? Math.max(0, ri.estimatedTotalSeconds() - ri.elapsedSeconds())
            : finish > 0 ? Math.max(0, finish - now) : -1;

        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("buildId", b.id());
        m.put("state", b.state() == null ? "queued" : b.state());
        m.put("name", name);
        m.put("btId", b.buildTypeId() == null ? "" : b.buildTypeId());
        m.put("webUrl", b.webUrl() == null ? "" : b.webUrl());
        m.put("pct", ri != null && ri.percentageComplete() != null ? ri.percentageComplete() : -1);
        m.put("leftSec", left);
        m.put("startSec", left < 0 && start > 0 ? Math.max(0, start - now) : -1);
        // How long it has been in this state — an estimate says when it ends, this says what it has
        // already cost. A chain sitting an hour in the agent queue looks identical to a fresh one
        // without it.
        long queued = TcDates.epochSeconds(b.queuedDate());
        long started = TcDates.epochSeconds(b.startDate());
        m.put("waitedSec", queued > 0 ? Math.max(0, (started > 0 ? started : now) - queued) : -1);
        m.put("elapsedSec", ri != null && ri.elapsedSeconds() != null ? ri.elapsedSeconds()
            : started > 0 ? Math.max(0, now - started) : -1);

        return m;
    }
}
