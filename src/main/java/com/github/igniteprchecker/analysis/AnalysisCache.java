package com.github.igniteprchecker.analysis;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.persist.SnapshotCache;
import com.github.igniteprchecker.persist.Snapshots;
import com.github.igniteprchecker.tc.TcClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Caches the expensive parts of an analysis, shared across users and PRs (the data is not
 * user-specific): a compact history per test and suite on the base branch and on PR branches, and the
 * whole result per build id. Entries expire after {@code analysis.cacheTtlMinutes}; results are also
 * refreshed by the warmer, and snapshotted to disk (with their expiry) so a restart doesn't start cold.
 * What TeamCity said about finished builds and PR branches is kept too, under its own rules (see
 * {@link BuildFacts}).
 */
@Component
public class AnalysisCache implements SnapshotCache {
    /**
     * Which wording the cached results' reasons and caveats carry. Bump it when the words or derived summary fields of
     * open-PR results change and the classification rules do not: the snapshot's results are then dropped and
     * recomputed, while {@link TestVerdict#RULES} stays, so the history of blocker deltas, which a rules bump would
     * drop, lives on. A merged PR keeps its verdict as it stood, earlier wording included: see {@link #carriedOver()}.
     */
    static final int TEXTS = 2;

    private final TtlCache<HistoryKey, RunHistory> history;
    private final TtlCache<HistoryKey, RunHistory> prBranchHistory;
    private final TtlCache<Long, AnalysisResult> results;
    private final TtlCache<Long, AnalysisResult> carriedOver;
    private final TtlCache<Long, String> revisions;
    private final BuildFacts facts = new BuildFacts();
    private final ObjectMapper mapper;

    private final PublicVerdicts published;
    private final List<Consumer<AnalysisResult>> listeners = new CopyOnWriteArrayList<>();

    public AnalysisCache(AnalysisProperties cfg, ObjectMapper mapper) {
        this(cfg, mapper, null);
    }

    @Autowired
    public AnalysisCache(AnalysisProperties cfg, ObjectMapper mapper, PublicVerdicts published) {
        this.published = published;
        long ttlMs = Duration.ofMinutes(cfg.cacheTtlMinutes()).toMillis();
        this.history = new TtlCache<>(ttlMs);
        this.prBranchHistory = new TtlCache<>(ttlMs);
        this.results = new TtlCache<>(ttlMs);
        this.carriedOver = new TtlCache<>(ttlMs);
        this.revisions = new TtlCache<>(ttlMs);
        this.mapper = mapper;
    }

    RunHistory history(long testId, String buildTypeId, Supplier<RunHistory> loader) {
        return history(testId, buildTypeId, "master", loader);
    }

    RunHistory history(long testId, String buildTypeId, String branch, Supplier<RunHistory> loader) {
        return history(testId, buildTypeId, branch, 0, loader);
    }

    RunHistory history(long testId, String suite, String branch, long cutoff, Supplier<RunHistory> loader) {
        return history.get(HistoryKey.of(testId, suite, branch, cutoff), loader);
    }

    /**
     * A test's latest runs in a suite on PR branches, all PRs together, so one fetch serves every PR the
     * test fails in. Kept like master history: it is a window of the latest runs as of its fetch.
     */
    RunHistory prBranchHistory(long testId, String buildTypeId, long cutoff, Supplier<RunHistory> loader) {
        return prBranchHistory.get(HistoryKey.of(testId, buildTypeId, "master", cutoff), loader);
    }

    /**
     * The revision a build ran on, {@code ""} when it has none. Only used where TeamCity didn't inline
     * revisions into the test occurrences; a build's revision never changes, and one suite build backs
     * the runs of hundreds of tests, so this collapses that fallback to one request per build. Not
     * snapshotted — it is cheap to re-learn and worthless once the builds age out.
     */
    String revision(long buildId, Supplier<String> loader) {
        return revisions.get(buildId, loader);
    }

    /** What TeamCity said about finished builds and PR branches, for a recompute to fetch only what is new. */
    BuildFacts facts() {
        return facts;
    }

    /** The cached result for a build, if fresh; never recomputes. */
    public Optional<AnalysisResult> peekResult(long buildId) {
        return results.peek(buildId).filter(this::matchesSelection);
    }

    private boolean matchesSelection(AnalysisResult r) {
        return chosenBaseline(r.prNumber(), r.buildId(), r.targetBranch())
            .map(base -> base.id() == r.baselineBuildId()).orElse(true);
    }

    boolean changeBase(PublicVerdicts.Report source, AnalysisResult result) {
        return published != null && published.changeBase(source, result);
    }

    /** Only an explicit comparison can select a target run that finished after the PR run. */
    Optional<TcClient.BaseRun> chosenBaseline(int pr, long build, String branch) {
        return published == null ? Optional.empty() : published.find("ignite", pr, build, null)
            .filter(r -> Objects.equals(branch, r.targetBranch()) && r.selectedBase())
            .map(r -> new TcClient.BaseRun(r.baselineBuildId(), r.baselineAt()));
    }

    void onUpdate(Consumer<AnalysisResult> listener) {
        if (listener != null)
            listeners.add(listener);
    }

    /** Restarts a cached result's TTL — per-build results are immutable, so this is always safe. */
    public void touchResult(long buildId) {
        results.touch(buildId);
    }

    public AnalysisResult putResult(long buildId, AnalysisResult result) {
        AnalysisResult stored = results.compute(buildId, (prev, fresh) -> mergeResult(prev, fresh, result));
        publish(stored);
        notifyListeners(stored);
        return stored;
    }

    /**
     * Atomically applies a suite-inclusion check to the currently cached result for the same PR, build and revision,
     * preserving any concurrent blocker or baseline updates.
     */
    public Optional<AnalysisResult> applyAbandonedTests(int pr, long buildId, String sha, AbandonedTests check) {
        if (check == null || PublicVerdicts.revision(sha) == null)
            return Optional.empty();

        var applied = new AnalysisResult[1];
        results.updateFresh(buildId, current -> {
            if (current.prNumber() != pr || current.mergedAt() > 0 || !sameCommit(current.revision(), sha))
                return current;
            if (current.abandonedTests() != null && current.abandonedTests().decided() && !check.decided())
                return current;
            if (check.equals(current.abandonedTests()))
                return current;
            AnalysisResult next = current.withAbandonedTests(check);
            applied[0] = next;
            return next;
        });
        if (applied[0] != null) {
            publish(applied[0]);
            notifyListeners(applied[0]);
            return Optional.of(applied[0]);
        }
        return Optional.empty();
    }

    private AnalysisResult mergeResult(AnalysisResult prev, boolean fresh, AnalysisResult incoming) {
        AnalysisResult candidate = preserveAbandonedTests(prev, incoming);
        if (prev != null && fresh && prev.prNumber() == candidate.prNumber()) {
            boolean sameTarget = Objects.equals(prev.targetBranch(), candidate.targetBranch());
            boolean prevSelectedBase = prev.baselineBuildId() > 0 && prev.finishedAt() > 0
                && prev.baselineAt() > prev.finishedAt();
            if (sameTarget && prevSelectedBase && (prev.baselineAt() > candidate.baselineAt()
                || prev.baselineAt() == candidate.baselineAt() && prev.baselineBuildId() > candidate.baselineBuildId()))
                return preserveAbandonedTests(candidate, prev);
            if (prev.computedAt() > candidate.computedAt() && !(candidate.mergedAt() > 0 && prev.mergedAt() == 0))
                return preserveAbandonedTests(candidate, prev);
        }
        return candidate;
    }

    private AnalysisResult preserveAbandonedTests(AnalysisResult source, AnalysisResult target) {
        if (target.abandonedTests() != null && target.abandonedTests().decided())
            return target;
        if (source != null && source.prNumber() == target.prNumber()
            && source.abandonedTests() != null && source.abandonedTests().decided()
            && sameCommit(source.revision(), target.revision()))
            return target.withAbandonedTests(source.abandonedTests());
        if (published != null && PublicVerdicts.revision(target.revision()) != null) {
            Optional<AbandonedTests> saved = published.decidedAbandonedTests("ignite", target.prNumber(),
                target.buildId(), target.revision());
            if (saved.isPresent())
                return target.withAbandonedTests(saved.get());
        }
        return target;
    }

    private static boolean sameCommit(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private void notifyListeners(AnalysisResult result) {
        for (Consumer<AnalysisResult> listener : listeners)
            listener.accept(result);
    }

    void publish(AnalysisResult result) {
        if (published != null)
            published.ignite(result);
    }

    /** Number of cached analysis results (per build id). */
    public int resultCount() {
        return results.size();
    }

    /** Number of cached master-history entries (one per test and suite). */
    public int historyCount() {
        return history.size();
    }

    /** The currently-fresh cached analysis results (for the flaky-stats harvester). */
    public List<AnalysisResult> freshResults() {
        return results.freshValues().stream().filter(this::matchesSelection).toList();
    }

    /**
     * The results a snapshot held in the words of an earlier {@link #TEXTS} under the current rules. No page gets
     * them: a PR merged shortly before the deploy has no other verdict from before its merge, and {@link MergedVerdicts}
     * keeps it from these. They expire as results do, and a flush leaves them.
     */
    public List<AnalysisResult> carriedOver() {
        return carriedOver.freshValues().stream().filter(this::matchesSelection).toList();
    }

    /**
     * A test's cached master history in a suite over all its runs, if still fresh (gives the fail-rate
     * without a TeamCity call).
     */
    public Optional<HistoryStats> historyOf(long testId, String buildTypeId) {
        return historyOf(testId, buildTypeId, "master");
    }

    public Optional<HistoryStats> historyOf(long testId, String buildTypeId, String branch) {
        return baseHistoryOf(testId, buildTypeId, branch).map(RunHistory::all);
    }

    Optional<RunHistory> baseHistoryOf(long testId, String buildTypeId, String branch) {
        return baseHistoryOf(testId, buildTypeId, branch, 0);
    }

    Optional<RunHistory> baseHistoryOf(long testId, String suite, String branch, long cutoff) {
        return history.peek(HistoryKey.of(testId, suite, branch, cutoff));
    }

    /** Sweeps out expired entries so long uptimes don't accumulate dead results/history in memory
     * (and the status page's cached-counts stay honest). */
    @Scheduled(fixedDelay = 600_000, initialDelay = 600_000)
    void evictExpired() {
        history.evictExpired();
        prBranchHistory.evictExpired();
        results.evictExpired();
        carriedOver.evictExpired();
        revisions.evictExpired();
        facts.evictExpired();
    }

    /**
     * Drops all cached results, per-test history and what TeamCity said about builds; the next analysis
     * recomputes from scratch.
     */
    public Cleared clear() {
        revisions.clear(); // an input to the results, not a result — nothing to report separately
        facts.clear();

        return new Cleared(results.clear(), history.clear() + prBranchHistory.clear());
    }

    /** How many entries a {@link #clear()} removed. */
    public record Cleared(int results, int history) {
    }

    @Override
    public String fileName() {
        return "analysis.json";
    }

    @Override
    public void saveTo(Path file) throws IOException {
        Snapshots.writeAtomic(mapper, file,
            new Persisted(history.export(), prBranchHistory.export(), results.export(), TestVerdict.RULES,
                facts.export(), TEXTS, carriedOver.export(), published != null && published.supports("ignite")));
    }

    @Override
    public void loadFrom(Path file) throws IOException {
        if (!Files.exists(file))
            return;

        Persisted p = mapper.readValue(file.toFile(), Persisted.class);
        // Older snapshots and private installations do not attest to the source of their builds. The regular
        // warmer will refill the public cache. A guest view must never trigger this work.
        if (published != null && published.supports("ignite") && !Boolean.TRUE.equals(p.publicIgnite()))
            return;

        // History doesn't depend on the rules, but it is master's latest runs as of its fetch, so it
        // must not outlive its TTL the way the immutable results below may. A snapshot from before
        // history kept its runs in order with their conditions has no masterHistory at all: that
        // history is simply re-fetched.
        if (p.masterHistory() != null)
            history.importUnexpired(p.masterHistory());
        if (p.prBranchHistory() != null)
            prBranchHistory.importUnexpired(p.prBranchHistory());
        // Results carry verdicts, and a cached result for an unchanged build is never recomputed (the
        // warmer keeps touching it), so verdicts from superseded rules, or in superseded words, would
        // otherwise outlive the deploy that changed them.
        boolean sameRules = p.rules() != null && p.rules() == TestVerdict.RULES;
        if (sameRules && p.texts() != null && p.texts() == TEXTS) {
            results.importAll(p.results());
            if (published != null)
                freshResults().forEach(published::ignite);
        }
        else if (sameRules && p.results() != null)
            carriedOver.importAll(p.results());
        // Carried over by an earlier start: they keep their expiry, so restarts do not keep them for good.
        if (sameRules && p.carriedOver() != null)
            carriedOver.importUnexpired(p.carriedOver());
        // What TeamCity said does not depend on the rules either; like history, it keeps its expiry.
        if (p.facts() != null)
            facts.importUnexpired(p.facts());
    }

    /**
     * Master history is per suite: one test id runs in several suites of a chain (the C++ tests run on
     * Windows, Linux and Clang), and each suite has its own failure rate on master.
     */
    record HistoryKey(long testId, String buildTypeId, @JsonInclude(JsonInclude.Include.NON_NULL) String branch,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) long cutoff) {
        static HistoryKey of(long testId, String suite, String branch, long cutoff) {
            // Snapshots written before release PRs contain only master history and have no branch field.
            return new HistoryKey(testId, suite, TcClient.isMaster(branch) ? null : Objects.requireNonNull(branch), cutoff);
        }
    }

    /**
     * Older snapshots carry master history this release cannot use, so it is not read: {@code history},
     * keyed by test id alone, mixes every suite of the test; {@code suiteHistory} keeps per suite only how
     * many runs failed, without their order or the JDK each ran on. A snapshot from before the words of the
     * results were versioned has no {@code texts}, and one from before results were carried over has no
     * {@code carriedOver}.
     */
    @JsonIgnoreProperties({"history", "suiteHistory"})
    private record Persisted(
        List<TtlCache.Snapshot<HistoryKey, RunHistory>> masterHistory,
        List<TtlCache.Snapshot<HistoryKey, RunHistory>> prBranchHistory,
        List<TtlCache.Snapshot<Long, AnalysisResult>> results,
        Integer rules,
        BuildFacts.Saved facts,
        Integer texts,
        List<TtlCache.Snapshot<Long, AnalysisResult>> carriedOver,
        Boolean publicIgnite
    ) {
    }
}
