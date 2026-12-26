package com.github.igniteprchecker.github;

import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GitProxyProperties;
import com.github.igniteprchecker.tc.PinnedRun;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Prepares one action's Ignite PR revisions before any existing builds are replaced. */
@Component
public class IgnitePrRuns {
    private static final String ROOT = "GitHubApacheIgnite";

    private static final String COMMENT = "Triggered by Ignite PR Checker";

    private final GithubClient github;

    private final TcClient tc;

    private final GitProxyProperties proxy;

    private final String runAll;

    @Autowired
    public IgnitePrRuns(GithubClient github, TcClient tc, GitProxyProperties proxy, AnalysisProperties analysis) {
        this.github = github;
        this.tc = tc;
        this.proxy = proxy;
        this.runAll = analysis.runAllBuildType();
    }

    private IgnitePrRuns(TcClient tc) {
        this.github = null;
        this.tc = tc;
        this.proxy = null;
        this.runAll = null;
    }

    public static IgnitePrRuns unpinned(TcClient tc) {
        return new IgnitePrRuns(tc);
    }

    public boolean enabled() {
        return proxy != null && proxy.enabled();
    }

    /** Reads the fresh head commit of {@code pr} when GitHub is wired for pinned runs. */
    public String headRevision(int pr) {
        return github == null ? null : github.prHeadSha(pr);
    }

    /** The head and target were read together before the target's baseline was checked. */
    public Prepared prepareRunAll(int pr, GithubClient.PrTarget target) {
        return enabled() ? pinned(pr, List.of(runAll), target.headSha()) : new Prepared(pr, Map.of(), null);
    }

    /** Reads the fresh head once and prepares every suite on that commit; failures leave existing runs alone. */
    public Prepared prepare(int pr, List<String> suites) {
        if (!enabled())
            return new Prepared(pr, Map.of(), null);

        return pinned(pr, suites, github.prHeadSha(pr));
    }

    /** A manual re-run must stay on the verified commit even when TeamCity reads GitHub directly. */
    static Prepared pinned(int pr, List<String> suites, String sha) {
        if (sha == null || !sha.matches("[0-9a-f]{40}"))
            throw new IllegalStateException("GitHub did not name a full head commit for PR " + pr);

        Map<String, PinnedRun> runs = new LinkedHashMap<>();
        for (String suite : suites) {
            runs.put(suite, new PinnedRun(suite, "pull/" + pr + "/head",
                List.of(PinnedRun.Pin.forRoot(ROOT, "refs/pull/" + pr + "/head", sha)), Map.of()));
        }

        return new Prepared(pr, runs, sha);
    }

    public TcModel.Build queueRunAll(String token, Prepared prepared, boolean top) {
        return prepared.runs().isEmpty() ? tc.triggerRunAll(token, prepared.pr(), top)
            : tc.queuePinned(token, prepared.runs().get(runAll), top, COMMENT);
    }

    public TcModel.Build queueOwnReplacingQueued(String token, String username, Prepared prepared, String suite,
        boolean top) {
        return queueOwnReplacingQueued(token, username, prepared, suite, top, COMMENT);
    }

    public TcModel.Build queueOwnReplacingQueued(String token, String username, Prepared prepared, String suite,
        boolean top, String comment) {
        String text = comment == null || comment.isBlank() ? COMMENT : comment;
        if (prepared.runs().isEmpty()) {
            if (COMMENT.equals(text))
                return tc.triggerOwnBuildReplacingQueued(token, username, suite, prepared.pr(), top);
            TcModel.Build queued = tc.triggerOwnBuildReplacingQueued(token, username, suite, prepared.pr(), top, text);

            return queued != null ? queued
                : tc.triggerOwnBuildReplacingQueued(token, username, suite, prepared.pr(), top);
        }

        return tc.queuePinnedOwnReplacingQueued(token, username, prepared.runs().get(suite), top, text);
    }

    /** Queues {@code suite} without cancelling any already-queued build of the same suite. */
    public TcModel.Build queueWithoutReplacing(String token, Prepared prepared, String suite, boolean top,
        String comment) {
        String text = comment == null || comment.isBlank() ? COMMENT : comment;
        return prepared.runs().isEmpty()
            ? tc.triggerSuiteWithoutReplacing(token, suite, prepared.pr(), top, text)
            : tc.queuePinned(token, prepared.runs().get(suite), top, text);
    }

    public static String commentForAttempt(String attemptId) {
        return attemptId == null || attemptId.isBlank() ? COMMENT : COMMENT + " [attempt:" + attemptId + "]";
    }

    public TcModel.Build queueReplacingQueued(String token, Prepared prepared, String suite, boolean top,
        String comment) {
        return prepared.runs().isEmpty() ? tc.triggerBuildReplacingQueued(token, suite, prepared.pr(), top, comment)
            : tc.queuePinnedReplacingQueued(token, prepared.runs().get(suite), top, comment);
    }

    /** All suites of one action, prepared on the same head; an empty map retains branch-based queueing. */
    public record Prepared(int pr, Map<String, PinnedRun> runs, String revision) {
        public Prepared(int pr, Map<String, PinnedRun> runs) {
            this(pr, runs, null);
        }

        public Prepared {
            runs = Map.copyOf(runs);
        }
    }
}
