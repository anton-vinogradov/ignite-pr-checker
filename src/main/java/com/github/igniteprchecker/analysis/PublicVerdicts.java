package com.github.igniteprchecker.analysis;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.igniteprchecker.analysis.model.AbandonedTests;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenGroup;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.analysis.model.ProblemKind;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.ShrunkSuite;
import com.github.igniteprchecker.analysis.model.SuiteChange;
import com.github.igniteprchecker.analysis.model.TargetAddition;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.analysis.model.TestVerdict.FilterReason;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.persist.SnapshotCache;
import com.github.igniteprchecker.persist.Snapshots;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Public reports outlive the analysis cache. The newest RunAll supplies the PR page, and its selected
 * target run survives subsequent suite re-runs and a cold analysis cache.
 */
@Component
public class PublicVerdicts implements SnapshotCache {
    static final int KEPT = 1_000;

    private static final String TC = "https://ci2.ignite.apache.org/";

    private static final Pattern OLD_MASTER_REASON = Pattern.compile(
        "pre-existing: fails ([1-9][0-9]{0,8})/([1-9][0-9]{0,8}) on master(?: on JDK .+)?");

    private final ObjectMapper mapper;
    private final MasterSuites masters;
    private final Set<String> projects = new HashSet<>();
    private final Map<Long, Report> reports = new LinkedHashMap<>();
    private Path snapshot;

    // MasterSuites reads AnalysisCache, which publishes here. Consult its local history only when a run finishes.
    public PublicVerdicts(ObjectMapper mapper, TeamcityProperties teamcity, GithubProperties github, ThinClients clients,
        AnalysisProperties analysis, @Lazy MasterSuites masters) {
        this.mapper = mapper;
        this.masters = masters;

        // A self-hosted checker can point its GitHub token, TeamCity URL or individual suites at private projects.
        if (!"apache/ignite".equals(github.repo()) || !"https://api.github.com".equals(github.apiUrl())
            || !"https://github.com".equals(github.webUrl()) || !TC.equals(teamcity.baseUrl().replaceAll("/+$", "") + "/"))
            return;

        if ("IgniteTests24Java8_RunAll".equals(analysis.runAllBuildType()))
            projects.add("ignite");
        ThinClients defaults = ThinClients.defaults();
        clients.all().stream().filter(c -> defaults.require(c.key()).equals(c)).forEach(c -> projects.add(c.key()));
    }

    public boolean supports(String project) {
        return projects.contains(project);
    }

    void ignite(AnalysisResult result) {
        remember("ignite", result.revision(), result.buildId(), result);
    }

    public void remember(String project, String sha, long build, AnalysisResult r) {
        remember(project, sha, build, r, null, null);
    }

    public void remember(String project, String sha, long build, AnalysisResult r, String igniteSha, Long rerunId) {
        if (!supports(project) || r.finishedAt() <= 0 || r.prNumber() <= 0 || build <= 0)
            return;
        // A finished RunAll can already include suites from a newer RunAll still in progress.
        if (r.live() && (!"ignite".equals(project) || r.buildId() != build || r.liveBuildId() <= build))
            return;

        keep(report(project, sha, build, r, igniteSha, rerunId));
    }

    public Report report(String project, String sha, long build, AnalysisResult r) {
        return report(project, sha, build, r, null, null);
    }

    public Report report(String project, String sha, long build, AnalysisResult r, String igniteSha, Long rerunId) {
        boolean same = "ignite".equals(project) && r.mergedAt() == 0 && !r.brokenSuites().isEmpty()
            && Caveats.onlyMasterFailures(r, masters);
        List<BrokenGroup> groups = BrokenGroup.of(r);
        List<Item> broken = new ArrayList<>();
        List<Item> skipped = new ArrayList<>();
        String recoveredBuild = null;
        for (BrokenGroup g : groups) {
            if (g.kind() == BrokenGroup.Kind.UPSTREAM) {
                if (g.root() != null)
                    broken.add(new Item(g.root().suiteName(), g.root().suiteBuildId(), null, cause(g.root(), r)));
                else if (recoveredBuild == null && g.upstream() != null)
                    recoveredBuild = BrokenGroup.nameOf(g.upstream().name(), g.upstream().suite());
                for (BrokenSuite s : g.suites())
                    skipped.add(new Item(s.suiteName(), s.suiteBuildId(), null, cause(s, r)));
                for (CancelledSuite c : g.cancelled())
                    skipped.add(new Item(c.suiteName(), c.suiteBuildId(), null, null));
            }
            else {
                for (BrokenSuite s : g.suites())
                    broken.add(new Item(s.suiteName(), s.suiteBuildId(), null, cause(s, r)));
            }
        }
        List<Item> cancelled = r.cancelledSuites().stream().filter(c -> c.failedUpstream() == null)
            .map(c -> new Item(c.suiteName(), c.suiteBuildId(), null, null)).toList();
        boolean interrupted = Caveats.neverRan(r) > 0;
        String failedBuild = failedRootOnly(r, groups, cancelled, interrupted);
        List<Item> unstable = r.unstableSuites().stream()
            .map(s -> new Item(s.suiteName(), s.suiteBuildId(), null, cause(s, r))).toList();
        List<RunRef> otherCodeRuns = r.otherCodeRuns().stream()
            .filter(ref -> ref != null && revision(ref.revision()) != null)
            .map(ref -> new RunRef(null, BrokenGroup.nameOf(ref.suiteName(), ref.suite()), ref.buildId(),
                revision(ref.revision())))
            .toList();
        List<SuiteChange> suiteChanges = r.suiteChanges().stream()
            .filter(c -> c != null && c.initialBuildId() > 0 && c.latestBuildId() > c.initialBuildId())
            .map(c -> c.forPublicReport(BrokenGroup.nameOf(c.suiteName(), c.suite()), revision(c.latestRevision())))
            .toList();

        return new Report(project, r.prNumber(), build, revision(sha), r.computedAt(), r.finishedAt(),
            Caveats.standing(r, null), r.suitesRan(), r.suitesReused(), !r.otherCodeRuns().isEmpty(), interrupted,
            same, r.incompleteSince() > 0, testsWithDoubts(r.blockers(), r), testsWithDoubts(r.watch(), r),
            tests(r.unverified()), List.copyOf(broken),
            r.shrunkSuites().stream().map(s -> new Item(s.suiteName(), s.suiteBuildId(), null,
                shrunkReason(s, r))).toList(),
            cancelled,
            r.filtered().stream().map(t -> test(t, filterReasonName(t))).toList(), TC,
            "ignite".equals(project) ? r.targetBranch() : null, r.missingBaselineSuites(),
            r.baselineBuildId(), r.baselineAt(), r.prEvidenceHash(), r.mergedAt(), failedBuild, List.copyOf(skipped),
            unstable, revision(igniteSha), rerunId != null && rerunId > 0 ? rerunId : null, recoveredBuild,
            otherCodeRuns, r.outdatedRules() ? null : TestVerdict.RULES, r.live() ? r.liveBuildId() : null,
            SuiteCheck.of(project, revision(sha), r.abandonedTests()), suiteChanges, r.targetAdditions());
    }

    private static String failedRootOnly(AnalysisResult r, List<BrokenGroup> groups, List<Item> cancelled,
        boolean interrupted) {
        if (groups.isEmpty() || groups.stream().anyMatch(g -> g.kind() != BrokenGroup.Kind.UPSTREAM)
            || groups.get(0).root() == null || interrupted || !cancelled.isEmpty() || r.live()
            || !r.otherCodeRuns().isEmpty() || !r.blockers().isEmpty() || !r.watch().isEmpty()
            || !r.filtered().isEmpty() || !r.unverified().isEmpty() || !r.shrunkSuites().isEmpty())
            return null;

        BrokenSuite root = groups.get(0).root();

        return BrokenGroup.nameOf(root.suiteName(), root.suite());
    }

    /** Publish the new base only if it can replace the same run both on disk and in memory. */
    boolean changeBase(Report source, AnalysisResult result) {
        Report next = report("ignite", result.revision(), result.buildId(), result);
        synchronized (this) {
            Report current = find("ignite", source.pr(), null, null).orElse(null);
            if (current == null || current.liveBuildId() != null || current.buildId() != next.buildId()
                || current.computedAt() > next.computedAt()
                || !current.matches("ignite", next.pr(), next.revision()) || !current.targetBranch().equals(next.targetBranch())
                || current.mergedAt() != null && current.mergedAt() > 0 || !next.selectedBase()
                || current.baselineAt() > next.baselineAt()
                || current.baselineAt() == next.baselineAt() && current.baselineBuildId() >= next.baselineBuildId())
                return false;
            next = preserveSuiteCheck(current, next);

            if (snapshot != null) {
                List<Report> copy = new ArrayList<>(reports.values());
                copy.remove(current);
                copy.add(next);
                try {
                    Snapshots.writeAtomic(mapper, snapshot, copy);
                }
                catch (IOException e) {
                    throw new UncheckedIOException("Could not save the selected target run", e);
                }
            }
            reports.remove(next.buildId());
            reports.put(next.buildId(), next);
            return true;
        }
    }

    private synchronized void keep(Report report) {
        if (!supports(report.project()) || !TC.equals(report.tcBase()))
            return;

        Report previous = reports.get(report.buildId());
        if (previous != null) {
            if (!previous.matches(report.project(), report.pr(), null)
                || previous.revision() != null && report.revision() != null
                    && !previous.revision().equalsIgnoreCase(report.revision()))
                return;
            if (previous.revision() != null && report.revision() == null)
                report = report.withRevision(previous.revision());
            report = preserveSuiteCheck(previous, report);
            if (previous.computedAt() == report.computedAt() && previous.incomplete() == report.incomplete()
                && !previous.suiteChanges().isEmpty() && report.suiteChanges().isEmpty())
                report = report.withSuiteChanges(previous.suiteChanges());
            if (previous.mergedAt() != null && previous.mergedAt() > 0
                && (report.mergedAt() == null || report.mergedAt() <= 0))
                return;

            // Snapshots can load in either order. Once a reader advanced the base, an older
            // calculation for this RunAll cannot move it back. A retarget starts a new comparison.
            boolean sameTarget = Objects.equals(previous.targetBranch(), report.targetBranch());
            if (previous.computedAt() > report.computedAt()
                || !previous.outdatedRules() && report.outdatedRules())
                return;
            if (sameTarget && previous.selectedBase() && (previous.baselineAt() > report.baselineAt()
                || previous.baselineAt() == report.baselineAt() && previous.baselineBuildId() > report.baselineBuildId()))
                return;
            // An incomplete Ignite lookup can miss a re-run even if the known build IDs are unchanged.
            if (!"ignite".equals(report.project()) && !previous.incomplete() && report.incomplete())
                return;
        }

        // A public snapshot can lack reasons or upstream grouping recovered from the same analysis. Keep the
        // revision TeamCity confirmed when the comment was published.
        if (previous != null && previous.computedAt() == report.computedAt()
            && Objects.equals(previous.mergedAt(), report.mergedAt())
            && previous.incomplete() == report.incomplete() && (previous.revision() != null || report.revision() == null)
            && (previous.filtered().stream().anyMatch(t -> t.reason() != null)
                && report.filtered().stream().noneMatch(t -> t.reason() != null)
                || !previous.skippedSuites().isEmpty() && report.skippedSuites().isEmpty()
                || !previous.suiteChanges().isEmpty() && report.suiteChanges().isEmpty()))
            return;

        reports.remove(report.buildId());
        reports.put(report.buildId(), report);
        if (reports.size() > KEPT) {
            // Evict old runs before discarding the only record of a PR's manual selection.
            long newest = report.buildId();
            long evict = reports.values().stream().filter(r -> r.buildId() != newest && (!r.selectedBase()
                || r.mergedAt() != null && r.mergedAt() > 0
                || find(r.project(), r.pr(), null, null).orElseThrow().buildId() != r.buildId()))
                .map(Report::buildId).findFirst().orElse(reports.keySet().iterator().next());
            reports.remove(evict);
        }
    }

    public synchronized Optional<Report> find(String project, int pr, Long build, String sha) {
        if (build != null)
            return Optional.ofNullable(reports.get(build)).filter(r -> r.matches(project, pr, sha));

        return reports.values().stream().filter(r -> r.matches(project, pr, sha))
            .max(Comparator.comparingLong(Report::buildId));
    }

    public synchronized Optional<AbandonedTests> decidedAbandonedTests(String project, int pr, long build, String sha) {
        if (revision(sha) == null)
            return Optional.empty();
        return find(project, pr, build, sha).map(Report::suiteCheck).filter(SuiteCheck::decided)
            .map(sc -> new AbandonedTests(sc.state(), sc.sha() != null ? sc.sha() : sha, sc.url(), sc.classes(), true,
                null));
    }

    public synchronized Optional<Report> applySuiteCheck(String project, int pr, long build, String sha,
        AbandonedTests check) {
        if (!supports(project) || check == null || revision(sha) == null)
            return Optional.empty();
        Report current = reports.get(build);
        if (current == null || !current.matches(project, pr, sha))
            return Optional.empty();
        SuiteCheck nextCheck = SuiteCheck.of(project, revision(sha), check);
        if (current.suiteCheck() != null && current.suiteCheck().decided()
            && (nextCheck == null || !nextCheck.decided()))
            return Optional.of(current);
        if (Objects.equals(current.suiteCheck(), nextCheck))
            return Optional.of(current);
        Report updated = current.withSuiteCheck(nextCheck);
        reports.put(build, updated);
        return Optional.of(updated);
    }

    public static String revision(String sha) {
        return sha != null && sha.matches("[0-9a-fA-F]{40}") ? sha : null;
    }

    private static List<Item> tests(List<TestVerdict> tests) {
        return tests.stream().map(t -> test(t, TestVerdict.NO_CONFIRMED_PASS.equals(t.reason())
            ? TestVerdict.NO_CONFIRMED_PASS : null)).toList();
    }

    private static List<Item> testsWithDoubts(List<TestVerdict> tests, AnalysisResult r) {
        return tests.stream().map(t -> test(t, doubtReason(t, Caveats.comparisonBranch(r)))).toList();
    }

    private static String doubtReason(TestVerdict t, String branch) {
        if (t.doubts().isEmpty())
            return null;
        List<String> parts = new ArrayList<>();
        if (t.doubts().contains(TestVerdict.Doubt.ONE_RUN))
            parts.add("1 run");
        if (t.doubts().contains(TestVerdict.Doubt.NO_MASTER_HISTORY))
            parts.add("master".equals(branch) ? "no master history" : "no history on " + branch);

        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    private static Item test(TestVerdict t, String reason) {
        String name = t.name() == null ? null : CauseClusters.AGENT_WORK_DIR.matcher(t.name()).replaceAll("");

        return new Item(t.suiteName(), t.suiteBuildId(), name, reason);
    }

    private static String filterReasonName(TestVerdict t) {
        FilterReason reason = filterReason(t);

        return reason == null ? null : reason.name();
    }

    // Before the category was saved, the analysis cache still held the explanation. Never copy it to a guest
    // or use today's master board to explain an old run. A failure count alone may not establish a streak.
    private static FilterReason filterReason(TestVerdict t) {
        if (t.filterReason() != null || t.reason() == null)
            return t.filterReason();

        String reason = t.reason();
        if (reason.equals("not failing in the last finished run (passed on re-run)"))
            return FilterReason.PASSED_LATER;
        if (reason.startsWith("flaky on other PR branches: "))
            return FilterReason.OTHER_PRS;
        if (reason.contains("flaky on branch: failed only the latest of "))
            return FilterReason.BRANCH_FLAKY;

        Matcher old = OLD_MASTER_REASON.matcher(reason);
        if (!old.matches())
            return null;

        int fails = Integer.parseInt(old.group(1));
        int runs = Integer.parseInt(old.group(2));
        if (fails > runs)
            return null;
        if (fails == runs && runs > 1)
            return FilterReason.MASTER_FAILING;
        if (fails < runs && fails < FlakyStats.BROKEN_STREAK)
            return FilterReason.MASTER_FLAKY;

        return FilterReason.MASTER_FAILURE;
    }

    private static String shrunkReason(ShrunkSuite s, AnalysisResult r) {
        return SuiteChange.shrunkText(s, Caveats.comparisonBranch(r));
    }

    // TeamCity messages can contain checkout commands, paths and credentials. Only publish known categories.
    private static String cause(BrokenSuite s, AnalysisResult r) {
        String target = Caveats.comparisonBranch(r);
        String base = primaryCause(s);
        String shortfall = s.forTarget(s.shortfall(), target);
        if (base != null)
            return shortfall == null ? base : base + " · " + shortfall;
        String ran = s.forTarget(BrokenSuite.ran(s.tests(), s.baseline()), target);
        if (ran != null)
            return ran;

        return s.tests() == 0 ? "failed without running tests" : "suite failed";
    }

    private static String primaryCause(BrokenSuite s) {
        if (s.compileError())
            return ProblemKind.COMPILATION.said();
        if (s.keptFromRunning())
            return ProblemKind.DEPENDENCY.said();
        if (s.artifactsUnavailable())
            return "artifacts unavailable";
        if (s.problems() != null) {
            for (String p : s.problems()) {
                if (p.startsWith("Failed to collect changes"))
                    return "failed to collect changes";
                if (p.equals(ProblemKind.TIMEOUT.said()) || p.equals(ProblemKind.EXIT_CODE.said())
                    || p.equals(ProblemKind.CRASH.said()) || p.equals("JVM crash"))
                    return p;
            }
        }

        return null;
    }

    @Override public String fileName() {
        return "public-verdicts.json";
    }

    @Override public synchronized void saveTo(Path file) throws IOException {
        Snapshots.writeAtomic(mapper, file, reports.values());
    }

    @Override public void loadFrom(Path file) throws IOException {
        snapshot = file;
        if (Files.exists(file)) {
            for (Report report : mapper.readValue(file.toFile(), Report[].class))
                keep(report);
        }
    }

    private static Report preserveSuiteCheck(Report previous, Report next) {
        if (previous == null || previous.suiteCheck() == null || !previous.suiteCheck().decided())
            return next;
        if (next.suiteCheck() != null && next.suiteCheck().decided())
            return next;
        if (previous.revision() != null && next.revision() != null
            && !previous.revision().equalsIgnoreCase(next.revision()))
            return next;

        return next.withSuiteCheck(previous.suiteCheck());
    }

    public record Item(String suiteName, long suiteBuildId, String name, String reason) {
    }

    public record SuiteCheck(AbandonedTests.State state, String sha, String url, List<String> classes,
        @JsonInclude(JsonInclude.Include.NON_NULL) AbandonedTests.Reason reason) {
        static final SuiteCheck NOT_APPLICABLE =
            new SuiteCheck(AbandonedTests.State.NOT_APPLICABLE, null, null, List.of(), null);

        public SuiteCheck(AbandonedTests.State state, String sha, String url, List<String> classes) {
            this(state, sha, url, classes, null);
        }

        public SuiteCheck {
            AbandonedTests clean = new AbandonedTests(state, sha, url, classes, true, reason);
            state = clean.state();
            sha = clean.sha();
            url = clean.url();
            classes = clean.classes();
            reason = clean.reason();
        }

        static SuiteCheck of(String project, String revision, AbandonedTests check) {
            if (!"ignite".equals(project))
                return NOT_APPLICABLE;
            if (check == null)
                return null;
            return new SuiteCheck(check.state(), check.sha() != null ? check.sha() : revision, check.url(),
                check.classes(), check.reason());
        }

        boolean decided() {
            return state == AbandonedTests.State.CLASSES_FOUND || state == AbandonedTests.State.NONE_FOUND
                || state == AbandonedTests.State.NOT_APPLICABLE;
        }
    }

    public record Report(String project, int pr, long buildId, String revision, long computedAt, long finishedAt,
        Caveats.Standing standing, int suitesRan, int suitesReused, boolean mixed, boolean interrupted,
        boolean onlyMasterFailures, boolean incomplete, List<Item> blockers, List<Item> watch, List<Item> unverified,
        List<Item> brokenSuites, List<Item> shrunkSuites, List<Item> cancelledSuites, List<Item> filtered, String tcBase,
        String targetBranch, List<String> missingBaselineSuites, long baselineBuildId, long baselineAt,
        String prEvidenceHash, Long mergedAt, String failedBuild, List<Item> skippedSuites, List<Item> unstableSuites,
        String igniteSha, Long rerunId, String recoveredBuild, List<RunRef> otherCodeRuns, Integer rules,
        Long liveBuildId, SuiteCheck suiteCheck, List<SuiteChange> suiteChanges, List<TargetAddition> targetAdditions) {
        public Report(String project, int pr, long buildId, String revision, long computedAt, long finishedAt,
            Caveats.Standing standing, int suitesRan, int suitesReused, boolean mixed, boolean interrupted,
            boolean onlyMasterFailures, boolean incomplete, List<Item> blockers, List<Item> watch,
            List<Item> unverified, List<Item> brokenSuites, List<Item> shrunkSuites, List<Item> cancelledSuites,
            List<Item> filtered, String tcBase, String targetBranch, List<String> missingBaselineSuites,
            long baselineBuildId, long baselineAt, String prEvidenceHash, Long mergedAt, String failedBuild,
            List<Item> skippedSuites, List<Item> unstableSuites, String igniteSha, Long rerunId, String recoveredBuild,
            List<RunRef> otherCodeRuns, Integer rules, Long liveBuildId, SuiteCheck suiteCheck) {
            this(project, pr, buildId, revision, computedAt, finishedAt, standing, suitesRan, suitesReused, mixed,
                interrupted, onlyMasterFailures, incomplete, blockers, watch, unverified, brokenSuites, shrunkSuites,
                cancelledSuites, filtered, tcBase, targetBranch, missingBaselineSuites, baselineBuildId, baselineAt,
                prEvidenceHash, mergedAt, failedBuild, skippedSuites, unstableSuites, igniteSha, rerunId,
                recoveredBuild, otherCodeRuns, rules, liveBuildId, suiteCheck, List.of(), List.of());
        }

        public Report(String project, int pr, long buildId, String revision, long computedAt, long finishedAt,
            Caveats.Standing standing, int suitesRan, int suitesReused, boolean mixed, boolean interrupted,
            boolean onlyMasterFailures, boolean incomplete, List<Item> blockers, List<Item> watch,
            List<Item> unverified, List<Item> brokenSuites, List<Item> shrunkSuites, List<Item> cancelledSuites,
            List<Item> filtered, String tcBase, String targetBranch, List<String> missingBaselineSuites,
            long baselineBuildId, long baselineAt, String prEvidenceHash, Long mergedAt, String failedBuild,
            List<Item> skippedSuites, List<Item> unstableSuites, String igniteSha, Long rerunId, String recoveredBuild,
            List<RunRef> otherCodeRuns, Integer rules, Long liveBuildId) {
            this(project, pr, buildId, revision, computedAt, finishedAt, standing, suitesRan, suitesReused, mixed,
                interrupted, onlyMasterFailures, incomplete, blockers, watch, unverified, brokenSuites, shrunkSuites,
                cancelledSuites, filtered, tcBase, targetBranch, missingBaselineSuites, baselineBuildId, baselineAt,
                prEvidenceHash, mergedAt, failedBuild, skippedSuites, unstableSuites, igniteSha, rerunId,
                recoveredBuild, otherCodeRuns, rules, liveBuildId,
                "ignite".equals(project) ? null : SuiteCheck.NOT_APPLICABLE);
        }

        public Report {
            // Older versions could clear a failed test when its suite passed without running it.
            if ("ignite".equals(project) && (rules == null || rules != TestVerdict.RULES)) {
                if (standing == Caveats.Standing.CLEAN)
                    standing = Caveats.Standing.UNPROVEN;
                onlyMasterFailures = false;
                // Older reports could count an unknown revision as a different commit.
                if (otherCodeRuns == null || otherCodeRuns.isEmpty())
                    mixed = false;
            }
            if (!"ignite".equals(project) && suiteCheck == null)
                suiteCheck = SuiteCheck.NOT_APPLICABLE;
            if (suiteCheck != null && suiteCheck.state() == AbandonedTests.State.CLASSES_FOUND) {
                if (standing == Caveats.Standing.CLEAN)
                    standing = Caveats.Standing.UNPROVEN;
                onlyMasterFailures = false;
            }
            // Ignite archives written before release-branch comparisons always used master.
            if (targetBranch == null && "ignite".equals(project))
                targetBranch = "master";
            missingBaselineSuites = missingBaselineSuites == null ? List.of() : List.copyOf(missingBaselineSuites);
            skippedSuites = skippedSuites == null ? List.of() : List.copyOf(skippedSuites);
            unstableSuites = unstableSuites == null ? List.of() : List.copyOf(unstableSuites);
            otherCodeRuns = otherCodeRuns == null ? List.of() : List.copyOf(otherCodeRuns);
            suiteChanges = suiteChanges == null ? List.of() : List.copyOf(suiteChanges);
            targetAdditions = targetAdditions == null ? List.of() : List.copyOf(targetAdditions);
        }

        @JsonProperty(value = "outdatedRules", access = JsonProperty.Access.READ_ONLY)
        public boolean outdatedRules() {
            return "ignite".equals(project) && (rules == null || rules != TestVerdict.RULES);
        }

        private Report withRevision(String sha) {
            return new Report(project, pr, buildId, sha, computedAt, finishedAt, standing, suitesRan, suitesReused,
                mixed, interrupted, onlyMasterFailures, incomplete, blockers, watch, unverified, brokenSuites,
                shrunkSuites, cancelledSuites, filtered, tcBase, targetBranch, missingBaselineSuites, baselineBuildId,
                baselineAt, prEvidenceHash, mergedAt, failedBuild, skippedSuites, unstableSuites, igniteSha, rerunId,
                recoveredBuild, otherCodeRuns, rules, liveBuildId, suiteCheck, suiteChanges, targetAdditions);
        }

        private Report withSuiteCheck(SuiteCheck check) {
            return new Report(project, pr, buildId, revision, computedAt, finishedAt, standing, suitesRan, suitesReused,
                mixed, interrupted, onlyMasterFailures, incomplete, blockers, watch, unverified, brokenSuites,
                shrunkSuites, cancelledSuites, filtered, tcBase, targetBranch, missingBaselineSuites, baselineBuildId,
                baselineAt, prEvidenceHash, mergedAt, failedBuild, skippedSuites, unstableSuites, igniteSha, rerunId,
                recoveredBuild, otherCodeRuns, rules, liveBuildId, check, suiteChanges, targetAdditions);
        }

        private Report withSuiteChanges(List<SuiteChange> changes) {
            return new Report(project, pr, buildId, revision, computedAt, finishedAt, standing, suitesRan, suitesReused,
                mixed, interrupted, onlyMasterFailures, incomplete, blockers, watch, unverified, brokenSuites,
                shrunkSuites, cancelledSuites, filtered, tcBase, targetBranch, missingBaselineSuites, baselineBuildId,
                baselineAt, prEvidenceHash, mergedAt, failedBuild, skippedSuites, unstableSuites, igniteSha, rerunId,
                recoveredBuild, otherCodeRuns, rules, liveBuildId, suiteCheck, changes, targetAdditions);
        }

        boolean selectedBase() {
            return "ignite".equals(project) && baselineBuildId > 0 && finishedAt > 0 && baselineAt > finishedAt;
        }

        private boolean matches(String project, int pr, String sha) {
            return this.pr == pr && this.project.equals(project) && (sha == null || sha.equalsIgnoreCase(revision));
        }
    }
}
