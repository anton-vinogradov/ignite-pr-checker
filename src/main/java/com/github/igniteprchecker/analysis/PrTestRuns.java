package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.PrTests;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcDates;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * How the PR's own new and changed test classes ran in its RunAll and its same-commit suite re-runs: each test's
 * status and duration there, and whether master has any runs of it. TcpDiscoveryClientTopologyGapTest came in with PR
 * 13327 taking 298 s and passing once, and now fails 18 of 100 master runs, noise in 77 PRs; nothing showed a new
 * test apart. Nothing here makes a PR run anything again.
 *
 * <p>Asked when a PR is viewed: one GitHub call for the PR's files, one TeamCity call for the runs of its test
 * classes in the chain (more only for hundreds of classes), and the master history of up to 20 failed tests of the
 * changed classes, shared with the analysis, which looks up the history of every failure it judges. A class the PR
 * adds has no master history to look up, and the card shows none for a test that passed. A PR with test classes also
 * gets Ignite's own check of its head for classes in no test suite ({@link AbandonedTestsCheck}), asked while
 * TeamCity says how the classes ran; the master histories are looked up side by side. For a class with no runs, what
 * the run's revision had of it: GitHub's comparison of that revision with the head, and Ignite's check of it unless
 * the class is new since. How the classes ran is kept for 15 minutes per PR and chain, for 2 while the chain goes,
 * the PR's files and a comparison for 15 minutes, the head for one, and Ignite's checks for as long as
 * AbandonedTestsCheck keeps them.
 */
@Component
public class PrTestRuns {
    private static final long KEEP_MS = 15 * 60_000L;

    /**
     * How long an answer about a chain still going is kept: its suites go on finishing, and a live verdict is
     * recomputed after as long (BlockerAnalyzer.isStale).
     */
    private static final long KEEP_RUNNING_MS = 2 * 60_000L;

    /** The most failed tests of changed classes whose master history one answer looks up. */
    static final int MASTER_LOOKUPS = 20;

    /** How long the PR's head is taken as known: the answer and the verdict of one settle ask it twice in a row. */
    private static final long KEEP_HEAD_MS = 60_000L;

    /** What a class name is made of, and so what may go into TeamCity's pattern unescaped. */
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** GitHub's statuses of a file at a path the base did not have it at. */
    private static final Set<String> NEW_AT_PATH = Set.of("added", "renamed", "copied");

    /** GitHub's statuses of a file the base had at the same path. */
    private static final Set<String> KEPT_AT_PATH = Set.of("modified", "changed", "unchanged");

    private final GithubClient github;

    private final TcClient tc;

    private final AnalysisCache cache;

    private final MergedVerdicts merged;

    private final AbandonedTestsCheck suites;

    private final Executor lookups;

    private final TtlCache<FileKey, List<GithubClient.PrFile>> files;

    private final TtlCache<Integer, String> heads;

    private final TtlCache<Asked, Ran> answers;

    private final TtlCache<Asked, Ran> runningAnswers;

    private final TtlCache<Between, GithubClient.Changes> changes;

    @Autowired
    public PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache,
        @Qualifier("prTestsExecutor") ExecutorService lookups, MergedVerdicts merged) {
        this(github, tc, cache, lookups, System::currentTimeMillis, merged);
    }

    public PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache,
        @Qualifier("prTestsExecutor") ExecutorService lookups) {
        this(github, tc, cache, lookups, System::currentTimeMillis, null);
    }

    /** Asks GitHub and TeamCity one thing after another, on the calling thread. */
    public PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache) {
        this(github, tc, cache, Runnable::run, System::currentTimeMillis, null);
    }

    PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache, LongSupplier nowMs) {
        this(github, tc, cache, Runnable::run, nowMs, null);
    }

    PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache, Executor lookups, LongSupplier nowMs) {
        this(github, tc, cache, lookups, nowMs, null);
    }

    PrTestRuns(GithubClient github, TcClient tc, AnalysisCache cache, Executor lookups, LongSupplier nowMs,
        MergedVerdicts merged) {
        this.github = github;
        this.tc = tc;
        this.cache = cache;
        this.merged = merged;
        this.lookups = lookups;
        this.suites = new AbandonedTestsCheck(github, nowMs);
        this.files = new TtlCache<>(KEEP_MS, nowMs);
        this.heads = new TtlCache<>(KEEP_HEAD_MS, nowMs);
        this.answers = new TtlCache<>(KEEP_MS, nowMs);
        this.runningAnswers = new TtlCache<>(KEEP_RUNNING_MS, nowMs);
        this.changes = new TtlCache<>(KEEP_MS, nowMs);
    }

    /**
     * How the PR's new and changed test classes ran in its RunAll chain {@code buildId}, which is still going when
     * {@code running}: an answer about it is not the one about the chain once it finished.
     */
    public PrTests of(String token, int pr, long buildId, boolean running) {
        return of(token, pr, buildId, running, "master", 0);
    }

    public PrTests of(String token, int pr, long buildId, boolean running, String targetBranch, long finishedBy) {
        TtlCache<Asked, Ran> kept = running ? runningAnswers : answers;
        Optional<AnalysisResult> verdict = knownVerdict(pr, buildId);
        Asked asked = new Asked(pr, buildId, targetBranch, finishedBy, verdict.map(PrTestRuns::evidenceOf).orElse(null));
        Optional<Ran> known = kept.peek(asked);
        List<ClassFile> classes;
        try {
            classes = known.isPresent() ? known.get().classes()
                : files.get(new FileKey(pr, targetBranch), () -> github.prTestFiles(pr)).stream().map(ClassFile::of).toList();
        }
        catch (RuntimeException e) {
            return new PrTests(buildId, List.of(), "GitHub could not list the PR's files", null, false);
        }
        if (classes.isEmpty())
            return new PrTests(buildId, List.of(), null, null, true);

        CompletableFuture<Head> checked = CompletableFuture.supplyAsync(() -> headOf(pr), lookups);
        Ran ran = known.orElseGet(() -> {
            Ran now = lookUp(token, pr, buildId, classes, running, targetBranch, finishedBy, verdict.orElse(null));
            if (now.keep())
                kept.put(asked, now);

            return now;
        });
        Head head = checked.join();
        Map<ClassFile, PrTests.AtRun> atRun = running || ran.byClass() == null ? Map.of()
            : atRun(token, buildId, head.sha(), unexplained(ran, head.check()));

        return answer(buildId, ran, head.check(), atRun);
    }

    /**
     * What Ignite's abandoned-tests check of the PR's head says when it finds classes in no test suite; empty when it
     * finds none, says nothing yet, or the PR adds and changes no test class.
     */
    public Optional<AbandonedTestsCheck.Outcome> notInAnySuite(int pr) {
        return notInAnySuite(pr, "master", null);
    }

    public Optional<AbandonedTestsCheck.Outcome> notInAnySuite(int pr, String targetBranch) {
        return notInAnySuite(pr, targetBranch, null);
    }

    public Optional<AbandonedTestsCheck.Outcome> notInAnySuite(int pr, String targetBranch, String sha) {
        try {
            if (files.get(new FileKey(pr, targetBranch), () -> github.prTestFiles(pr)).isEmpty())
                return Optional.empty();

            String commit = sha != null && !sha.isBlank() ? sha : head(pr);
            AbandonedTestsCheck.Outcome check = commit == null ? null : suites.of(commit);

            return check != null && check.state() == PrTests.SuiteCheck.State.FAILED ? Optional.of(check)
                : Optional.empty();
        }
        catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** What Ignite's abandoned-tests check says of commit {@code sha}, kept as for the PR's card. */
    public AbandonedTestsCheck.Outcome suiteCheck(String sha) {
        return suites.of(sha);
    }

    /** Sweeps out expired answers and file lists (see TtlCache.evictExpired). */
    @Scheduled(fixedDelay = 600_000, initialDelay = 600_000)
    void evictExpired() {
        files.evictExpired();
        heads.evictExpired();
        answers.evictExpired();
        runningAnswers.evictExpired();
        changes.evictExpired();
        suites.evictExpired();
    }

    private Ran lookUp(String token, int pr, long buildId, List<ClassFile> classes, boolean running,
        String targetBranch, long finishedBy, AnalysisResult verdict) {
        List<String> names = classes.stream().map(ClassFile::simple).filter(n -> CLASS_NAME.matcher(n).matches())
            .distinct().toList();
        List<MatchedRun> wave0Matched;
        List<MatchedRun> rerunMatched = new ArrayList<>();
        boolean truncated;
        try {
            Optional<List<TcModel.TestOccurrence>> runs = tc.testRunsOfClasses(token, buildId, names);
            if (runs.isEmpty())
                return new Ran(classes, null, "TeamCity does not answer how they ran", true);
            truncated = runs.get().size() >= TcClient.CLASS_RUNS_MAX;
            wave0Matched = matchClasses(classes, runs.get());

            Map<String, Integer> wave0BySuite = new LinkedHashMap<>();
            Set<ClassFile> seenInWave0 = new HashSet<>();
            for (MatchedRun m : wave0Matched) {
                seenInWave0.add(m.cls());
                if (m.run().suite() != null)
                    wave0BySuite.merge(m.run().suite(), 1, Integer::sum);
            }
            boolean anyClassUnseenInWave0 = seenInWave0.size() < classes.size();
            AnalysisCache.ChainReruns reruns = resolveChainReruns(token, pr, buildId, running, verdict);
            List<Map.Entry<String, List<Long>>> suitesToAsk = reruns.rerunBuildsBySuite().entrySet().stream()
                .filter(e -> !e.getValue().isEmpty()
                    && (anyClassUnseenInWave0
                        || wave0BySuite.containsKey(e.getKey())
                        || reruns.incompleteWave0Suites() == null
                        || reruns.incompleteWave0Suites().contains(e.getKey())))
                .toList();
            List<RerunFetch> fetched = suitesToAsk.size() <= 1
                ? suitesToAsk.stream().map(e -> fetchSuiteReruns(token, e.getKey(), e.getValue(), names, classes,
                    reruns.incompleteWave0Suites(), wave0BySuite)).toList()
                : suitesToAsk.stream()
                    .map(e -> CompletableFuture.supplyAsync(() -> fetchSuiteReruns(token, e.getKey(), e.getValue(),
                        names, classes, reruns.incompleteWave0Suites(), wave0BySuite), lookups))
                    .toList().stream().map(CompletableFuture::join).toList();
            for (RerunFetch f : fetched) {
                if (f.rejected())
                    return new Ran(classes, null, "TeamCity does not answer how they ran", true);
                if (f.truncated())
                    truncated = true;
                rerunMatched.addAll(f.runs());
            }
        }
        catch (RuntimeException e) {
            return new Ran(classes, null, "TeamCity could not be asked how they ran", false);
        }

        Map<ClassFile, List<PrTests.Run>> byClass = mergeRuns(wave0Matched, rerunMatched);

        List<String> notes = new ArrayList<>();
        if (running)
            notes.add("the RunAll is still going");
        if (truncated)
            notes.add("only the first " + TcClient.CLASS_RUNS_MAX + " runs were read");

        withMasterRuns(token, byClass, targetBranch, finishedBy).ifPresent(notes::add);

        return new Ran(classes, byClass, notes.isEmpty() ? null : String.join("; ", notes), true);
    }

    private Optional<AnalysisResult> knownVerdict(int pr, long buildId) {
        if (cache == null)
            return Optional.empty();
        Optional<AnalysisResult> cached = cache.peekResult(buildId).filter(r -> r.prNumber() == pr);
        if (cached.isPresent() || merged == null)
            return cached;

        return merged.verdict(pr).filter(r -> r.buildId() == buildId);
    }

    private static String evidenceOf(AnalysisResult r) {
        return r.prEvidenceHash() != null ? r.prEvidenceHash() : String.valueOf(r.branchWatermarkAt());
    }

    private AnalysisCache.ChainReruns resolveChainReruns(String token, int pr, long buildId, boolean running,
        AnalysisResult verdict) {
        if (cache == null)
            return new AnalysisCache.ChainReruns(Map.of(), Set.of());
        Optional<AnalysisCache.ChainReruns> cached = cache.chainReruns(buildId);
        if (cached.isPresent())
            return cached.get();
        if (verdict == null || verdict.queuedAt() <= 0)
            return new AnalysisCache.ChainReruns(Map.of(), Set.of());

        TcModel.Build chainBuild = cache.facts().chain(buildId, () -> tc.getBuildWithDeps(token, buildId));
        ChainCollector.Wave0Suites wave0 = ChainCollector.wave0Suites(chainBuild, verdict.shrunkSuites());
        if (wave0.buildIds().isEmpty())
            return new AnalysisCache.ChainReruns(Map.of(), Set.of());

        List<TcModel.Build> branch = verdict.mergedAt() > 0
            ? tc.branchBuilds(token, pr).stream()
                .filter(b -> "finished".equalsIgnoreCase(b.state()) && b.canceledInfo() == null
                    && TcDates.epochSeconds(b.queuedDate()) > 0
                    && TcDates.epochSeconds(b.queuedDate()) <= verdict.mergedAt())
                .toList()
            : tc.finishedBuildsSince(token, pr, TcDates.format(verdict.queuedAt()));
        Map<String, Set<Long>> bySuite = new LinkedHashMap<>();
        for (TcModel.Build b : branch) {
            String suite = b.buildTypeId();
            if (suite == null || !wave0.buildIds().containsKey(suite))
                continue;
            if (b.id() > wave0.buildIds().get(suite))
                bySuite.computeIfAbsent(suite, k -> new HashSet<>()).add(b.id());
        }
        Map<String, List<Long>> sorted = new LinkedHashMap<>();
        bySuite.forEach((suite, ids) -> sorted.put(suite, ids.stream().sorted().toList()));
        AnalysisCache.ChainReruns resolved = new AnalysisCache.ChainReruns(Map.copyOf(sorted), wave0.incomplete());
        if (!running)
            cache.putChainReruns(buildId, resolved);

        return resolved;
    }

    private RerunFetch fetchSuiteReruns(String token, String suite, List<Long> rerunIds, List<String> names,
        List<ClassFile> classes, Set<String> incompleteWave0, Map<String, Integer> wave0BySuite) {
        boolean wave0Complete = incompleteWave0 != null && !incompleteWave0.contains(suite);
        int expected = wave0BySuite.getOrDefault(suite, 0);
        List<MatchedRun> runs = new ArrayList<>();
        boolean truncated = false;
        for (int i = rerunIds.size() - 1; i >= 0; i--) {
            Optional<List<TcModel.TestOccurrence>> occ = tc.testRunsOfClasses(token, rerunIds.get(i), names);
            if (occ.isEmpty())
                return new RerunFetch(true, false, List.of());
            if (occ.get().size() >= TcClient.CLASS_RUNS_MAX)
                truncated = true;
            List<MatchedRun> inBuild = matchClasses(classes, occ.get());
            runs.addAll(inBuild);
            if (wave0Complete && expected > 0 && inBuild.size() >= expected)
                break;
        }

        return new RerunFetch(false, truncated, runs);
    }

    private static List<MatchedRun> matchClasses(List<ClassFile> classes, List<TcModel.TestOccurrence> occurrences) {
        List<MatchedRun> matched = new ArrayList<>();
        for (TcModel.TestOccurrence o : occurrences) {
            if (o.name() == null || o.test() == null)
                continue;
            classes.stream().filter(c -> c.ran(o.name())).findFirst()
                .ifPresent(c -> matched.add(new MatchedRun(c, run(o))));
        }

        return matched;
    }

    private static Map<ClassFile, List<PrTests.Run>> mergeRuns(List<MatchedRun> wave0, List<MatchedRun> reruns) {
        Map<ClassFile, List<PrTests.Run>> byClass = new LinkedHashMap<>();
        for (MatchedRun m : wave0)
            byClass.computeIfAbsent(m.cls(), k -> new ArrayList<>()).add(m.run());
        if (reruns.isEmpty())
            return byClass;

        for (MatchedRun m : reruns)
            byClass.computeIfAbsent(m.cls(), k -> new ArrayList<>()).add(m.run());

        byClass.replaceAll((cls, all) -> {
            Map<SuiteTest, BestBuild> winners = new LinkedHashMap<>();
            for (PrTests.Run r : all) {
                SuiteTest key = new SuiteTest(r.suite(), r.testId());
                winners.merge(key, new BestBuild(hasResult(r.status()), r.suiteBuildId()), BestBuild::better);
            }
            List<PrTests.Run> kept = new ArrayList<>();
            Set<String> seenOccurrences = new HashSet<>();
            for (PrTests.Run r : all) {
                BestBuild winner = winners.get(new SuiteTest(r.suite(), r.testId()));
                if (r.suiteBuildId() == winner.suiteBuildId() && hasResult(r.status()) == winner.hasResult()
                    && (r.occurrenceId() == null || seenOccurrences.add(r.occurrenceId())))
                    kept.add(r);
            }

            return kept;
        });

        return byClass;
    }

    private static boolean hasResult(String status) {
        return "SUCCESS".equals(status) || "FAILURE".equals(status);
    }

    /** The PR's head and what Ignite's check says of it; the check is unknown when GitHub could not name the head. */
    private Head headOf(int pr) {
        String head = head(pr);

        return new Head(head, head == null
            ? AbandonedTestsCheck.Outcome.unknown(null, null, "GitHub could not name the PR's head", false)
            : suites.of(head));
    }

    /** The PR's head commit; null when GitHub could not say. */
    private String head(int pr) {
        try {
            return heads.get(pr, () -> Objects.requireNonNull(github.prOutcome(pr).headSha(), "head"));
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The classes with no runs whose absence Ignite's check leaves to explain: it passed, or failed naming others. Any
     * other state of the check explains nothing, and asks nothing more of GitHub.
     */
    private static List<ClassFile> unexplained(Ran ran, AbandonedTestsCheck.Outcome check) {
        if (!check.decided())
            return List.of();

        return ran.classes().stream().filter(c -> !ran.byClass().containsKey(c) && !c.notInSuite(check)).toList();
    }

    /**
     * What the run's revision had of each class: by GitHub's comparison of it with the head, a class new under its
     * name since; by Ignite's check of it, asked only for the others, a class in no suite then, or one the check
     * passed. A class is left out when that cannot be told: after a rebase or a force-push the comparison holds
     * master's changes too, a list cut short may miss the file, and the check of that revision may tell nothing.
     */
    private Map<ClassFile, PrTests.AtRun> atRun(String token, long buildId, String head, List<ClassFile> classes) {
        if (classes.isEmpty() || head == null)
            return Map.of();

        try {
            String built = cache.revision(buildId, () -> tc.buildRevision(token, buildId).orElse(""));
            if (built.isEmpty())
                return Map.of();

            GithubClient.Changes since = built.equals(head) ? GithubClient.Changes.NONE
                : changes.get(new Between(built, head), () -> github.changesBetween(built, head));
            Map<ClassFile, PrTests.AtRun> at = new LinkedHashMap<>();
            List<ClassFile> there = new ArrayList<>();
            for (ClassFile c : classes) {
                if (c.newSince(since))
                    at.put(c, PrTests.AtRun.ABSENT);
                else
                    there.add(c);
            }
            if (there.isEmpty())
                return at;

            AbandonedTestsCheck.Outcome then = suites.of(built);
            for (ClassFile c : there) {
                if (c.notInSuite(then))
                    at.put(c, PrTests.AtRun.IN_NO_SUITE);
                else if (then.decided() && c.keptSince(since))
                    at.put(c, PrTests.AtRun.PASSED_CHECK);
            }

            return at;
        }
        catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static PrTests answer(long buildId, Ran ran, AbandonedTestsCheck.Outcome check,
        Map<ClassFile, PrTests.AtRun> atRun) {
        Map<ClassFile, List<PrTests.Run>> byClass = ran.byClass() == null ? Map.of() : ran.byClass();
        List<PrTests.TestClass> tested = ran.classes().stream()
            .map(c -> new PrTests.TestClass(c.fqcn(), c.path(), c.added(), byClass.getOrDefault(c, List.of()).stream()
                .sorted(Comparator.comparing(PrTests.Run::name)).toList(), c.notInSuite(check), atRun.get(c)))
            .toList();
        List<String> elsewhere = check.classes().stream()
            .filter(name -> ran.classes().stream().noneMatch(c -> c.fqcn().equals(name))).toList();

        return new PrTests(buildId, tested, ran.note(),
            new PrTests.SuiteCheck(check.state(), check.sha(), check.url(), check.reason(), elsewhere),
            ran.byClass() != null);
    }

    /**
     * Fills in master's run count for the failed tests of changed classes, up to {@link #MASTER_LOOKUPS} of them; a
     * muted failure is left out, as the verdict does not judge it. The analysis cache answers on the calling thread,
     * and TeamCity is asked the rest side by side. Returns the note on the failures left without a lookup, if any:
     * it counts every failure of the changed classes, as the card lists them.
     */
    private Optional<String> withMasterRuns(String token, Map<ClassFile, List<PrTests.Run>> byClass, String targetBranch, long finishedBy) {
        List<PrTests.Run> failed = byClass.entrySet().stream()
            .filter(e -> !e.getKey().added())
            .flatMap(e -> e.getValue().stream())
            .filter(r -> "FAILURE".equals(r.status()))
            .toList();
        List<PrTests.Run> judged = failed.stream().filter(r -> !r.muted()).toList();

        Map<PrTests.Run, CompletableFuture<PrTests.Run>> looking = new LinkedHashMap<>();
        for (PrTests.Run r : judged.subList(0, Math.min(MASTER_LOOKUPS, judged.size()))) {
            Optional<RunHistory> known = cache.baseHistoryOf(r.testId(), r.suite(), targetBranch, finishedBy);
            looking.put(r, known.isPresent()
                ? CompletableFuture.completedFuture(withMasterRuns(r, known.get().all().runs()))
                : CompletableFuture.supplyAsync(() -> withMasterRuns(r, masterRuns(token, r, targetBranch, finishedBy)), lookups));
        }

        byClass.replaceAll((c, runs) -> runs.stream()
            .map(r -> looking.containsKey(r) ? looking.get(r).join() : r).toList());

        return judged.size() > MASTER_LOOKUPS ? Optional.of("the checker looked up " + targetBranch + " history for only "
            + MASTER_LOOKUPS + " of " + failed.size() + " failed tests of changed classes") : Optional.empty();
    }

    /** How many master runs of the test are on record, null when TeamCity can't say. */
    private Integer masterRuns(String token, PrTests.Run r, String targetBranch, long finishedBy) {
        try {
            if (finishedBy > 0)
                return cache.history(r.testId(), r.suite(), targetBranch, finishedBy, () -> RunHistory.ofMaster(
                    tc.getBaseBranchHistory(token, r.testId(), r.suite(), targetBranch, finishedBy))).all().runs();
            if (TcClient.isMaster(targetBranch))
                return cache.history(r.testId(), r.suite(),
                    () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, r.testId(), r.suite()))).all().runs();
            return cache.history(r.testId(), r.suite(), targetBranch,
                () -> RunHistory.ofMaster(tc.getBaseBranchHistory(token, r.testId(), r.suite(), targetBranch))).all().runs();
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private static PrTests.Run withMasterRuns(PrTests.Run r, Integer masterRuns) {
        return new PrTests.Run(r.testId(), r.name(), r.suite(), r.suiteBuildId(), r.suiteName(), r.occurrenceId(),
            r.status(), r.durationMs(), masterRuns, r.muted());
    }

    private static PrTests.Run run(TcModel.TestOccurrence o) {
        TcModel.BuildRef b = o.build();
        String suite = b == null ? null : b.buildTypeId();
        String suiteName = b != null && b.buildType() != null && b.buildType().name() != null ? b.buildType().name()
            : suite;

        return new PrTests.Run(o.test().id(), o.name(), suite, b == null ? 0 : b.id(), suiteName, o.id(), o.status(),
            o.duration() == null ? 0 : o.duration(), null, Boolean.TRUE.equals(o.muted()));
    }

    /** One PR's question about one of its chains. */
    private record FileKey(int pr, String targetBranch) {
    }

    private record Asked(int pr, long buildId, String targetBranch, long finishedBy, String evidence) {
    }

    private record MatchedRun(ClassFile cls, PrTests.Run run) {
    }

    private record RerunFetch(boolean rejected, boolean truncated, List<MatchedRun> runs) {
    }

    private record SuiteTest(String suite, long testId) {
    }

    private record BestBuild(boolean hasResult, long suiteBuildId) {
        static BestBuild better(BestBuild a, BestBuild b) {
            if (a.hasResult != b.hasResult)
                return a.hasResult ? a : b;

            return b.suiteBuildId >= a.suiteBuildId ? b : a;
        }
    }

    /**
     * How the PR's test classes ran in a chain: {@code byClass} holds the runs, null when TeamCity did not say;
     * {@code note} says what is missing. {@code keep}: no GitHub or TeamCity error cut it short, so it may be kept.
     */
    private record Ran(List<ClassFile> classes, Map<ClassFile, List<PrTests.Run>> byClass, String note,
        boolean keep) {
    }

    /** The revision a chain ran on, and the PR's head. */
    private record Between(String built, String head) {
    }

    /** The PR's head commit, null when GitHub could not say, and Ignite's check of it. */
    private record Head(String sha, AbandonedTestsCheck.Outcome check) {
    }

    /**
     * A test class as its file names it: the package is the path under {@code java/}, when the path has one, as in
     * {@code modules/core/src/test/java/org/apache/ignite/FooTest.java}.
     */
    private record ClassFile(String fqcn, String simple, String path, boolean added) {
        static ClassFile of(GithubClient.PrFile f) {
            String noExt = f.path().substring(0, f.path().length() - ".java".length());
            int java = noExt.lastIndexOf("/java/");
            String fqcn = (java >= 0 ? noExt.substring(java + "/java/".length())
                : noExt.substring(noExt.lastIndexOf('/') + 1)).replace('/', '.');

            return new ClassFile(fqcn, fqcn.substring(fqcn.lastIndexOf('.') + 1), f.path(), "added".equals(f.status()));
        }

        /**
         * Whether TeamCity's test name, {@code "SomeTestSuite: org.apache.ignite.FooTest.testBar[param]"}, is a test
         * of this class: a nested class's too, and one named without its package.
         */
        boolean ran(String testName) {
            int suite = testName.indexOf(": ");
            String test = suite >= 0 ? testName.substring(suite + 2) : testName;

            return test.startsWith(fqcn + ".") || test.startsWith(fqcn + "$") || test.startsWith(simple + ".");
        }

        /** Whether Ignite's check finds this class in no test suite: a class nested in it is named apart. */
        boolean notInSuite(AbandonedTestsCheck.Outcome check) {
            return check.classes().contains(fqcn);
        }

        /** Whether the file came to its path after the base of {@code since}: added, or renamed or copied there. */
        boolean newSince(GithubClient.Changes since) {
            return !since.rewritten() && NEW_AT_PATH.contains(since.files().getOrDefault(path, ""));
        }

        /**
         * Whether the base of {@code since} had the file at its path: GitHub lists it as changed there, or leaves it
         * out of a list that is complete.
         */
        boolean keptSince(GithubClient.Changes since) {
            if (since.rewritten())
                return false;

            String status = since.files().get(path);

            return status == null ? since.complete() : KEPT_AT_PATH.contains(status);
        }
    }
}
