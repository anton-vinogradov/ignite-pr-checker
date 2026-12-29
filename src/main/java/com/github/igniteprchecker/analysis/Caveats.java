package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenGroup;
import com.github.igniteprchecker.analysis.model.RunRef;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Why an empty blocker list may still not mean "this PR is fine": the run behind it never covered
 * everything (aborted, suites without a reliable result, suites that ran far fewer tests than
 * master, failed tests TeamCity errors kept from being checked, a newer run still going), or it no
 * longer describes the PR's code (commits pushed since, or suites re-run on other commits: a mixed run).
 * Every surface states these next to the verdict instead of showing a bare green tick.
 */
public final class Caveats {
    /** How many causes a caveat about broken suites names before "…". */
    private static final int CAUSES_SHOWN = 3;

    /** How much of a TeamCity message a caveat quotes. */
    private static final int CAUSE_CHARS = 80;

    /** What the caveat about broken suites said of their causes before it named them; see {@link #keyOf}. */
    private static final String UNNAMED_CAUSES = "compilation error, timeout, crash";

    private static final String NEWER_RUN_GOING = "a newer run is still going — its unfinished suites can still fail";

    private static final String CURRENT_RUN_GOING = "this run is still going — its unfinished suites can still fail";

    static final String TEAMCITY_ERRORS = "TeamCity errors prevented verifying part of this run";

    static final String HEAD_UNVERIFIED = "could not verify whether new commits were pushed since this run";

    /** How many suites of one commit the caveat about a mixed run names before "and N more". */
    private static final int RERUNS_NAMED = 3;

    private Caveats() {
    }

    /**
     * Reasons this run cannot prove the PR clean, as plain sentences; empty when it can.
     * {@code commitsAhead} is null when nobody checked whether the PR head has moved, negative when checking failed.
     */
    public static List<String> of(AnalysisResult r, Integer commitsAhead) {
        List<String> out = onPage(r);
        if (!r.otherCodeRuns().isEmpty())
            out.add(mixed(r));
        else if (commitsAhead != null && commitsAhead > 0)
            out.add(pushedSince(commitsAhead));
        else if (commitsAhead != null && commitsAhead < 0)
            out.add(HEAD_UNVERIFIED);

        return out;
    }

    /**
     * The caveats the page lists under the verdict: those of {@link #of}, but the one about the code the run tested.
     * The page says that in its own line, next to the PR's head.
     */
    public static List<String> onPage(AnalysisResult r) {
        Gaps g = Gaps.of(r);
        List<String> out = new ArrayList<>(g.upstream());
        if (r.outdatedRules())
            out.add("This report may be missing the latest suite re-runs.");
        if (g.neverRan() > 0)
            out.add("the RunAll was interrupted — " + suites(g.neverRan()) + " never ran");
        if (g.broken() > 0) {
            out.add(suites(g.broken()) + (g.broken() == 1 ? " has" : " have") + " no reliable result ("
                + causesOf(g.causes(), comparisonBranch(r)) + ")");
        }
        if (g.shrunk() > 0) {
            boolean allInitial = !r.shrunkSuites().isEmpty()
                && r.shrunkSuites().stream().allMatch(com.github.igniteprchecker.analysis.model.ShrunkSuite::fromInitialRun);
            boolean anyInitial = !r.shrunkSuites().isEmpty()
                && r.shrunkSuites().stream().anyMatch(com.github.igniteprchecker.analysis.model.ShrunkSuite::fromInitialRun);
            if (allInitial)
                out.add(suites(g.shrunk()) + " ran fewer tests than in the initial run");
            else if (anyInitial)
                out.add(suites(g.shrunk()) + " ran fewer tests");
            else {
                out.add(suites(g.shrunk()) + " ran fewer tests than the same " + (g.shrunk() == 1 ? "suite" : "suites")
                    + " on " + comparisonBranch(r));
            }
        }
        if (!r.missingBaselineSuites().isEmpty())
            out.add("No comparable run on " + comparisonBranch(r) + " for " + named(r.missingBaselineSuites()));
        long skipped = r.unverified().stream().filter(t -> TestVerdict.NO_CONFIRMED_PASS.equals(t.reason())).count();
        if (skipped > 0)
            out.add(TestVerdict.NO_CONFIRMED_PASS);
        long unchecked = g.unchecked() - skipped;
        if (unchecked > 0)
            out.add(unchecked + " failed test" + (unchecked == 1 ? "" : "s") + " could not be checked (TeamCity errors)");
        else if (r.incompleteSince() > 0)
            out.add(TEAMCITY_ERRORS);
        if (g.live())
            out.add(r.liveBuildId() == r.buildId() ? CURRENT_RUN_GOING : NEWER_RUN_GOING);

        return out;
    }

    /**
     * The caveat of a mixed run, a verdict that reads suites re-run on other commits than the RunAll: "mixed run —
     * Control Utility 5 re-ran on 9b02561, the rest of the RunAll ran on c577b18; only a RunAll of the PR's head can
     * prove it clean". It stands for the caveat of commits pushed since: the reruns may have tested the PR's head.
     */
    public static String mixed(AnalysisResult r) {
        Map<String, List<String>> byCommit = new LinkedHashMap<>();
        for (RunRef run : r.otherCodeRuns())
            byCommit.computeIfAbsent(shortSha(run.revision()), c -> new ArrayList<>()).add(run.suiteName());

        List<String> groups = new ArrayList<>();
        byCommit.forEach((commit, names) -> groups.add(named(names) + (groups.isEmpty() ? " re-ran on " : " on ")
            + commit));

        return "mixed run — " + String.join(", ", groups) + ", the rest of the RunAll ran on " + shortSha(r.revision())
            + "; only a RunAll of the PR's head can prove it clean";
    }

    /** "A", "A and B", "A, B and C", "A, B, C and 2 more suites". */
    private static String named(List<String> names) {
        List<String> shown = names.size() > RERUNS_NAMED ? names.subList(0, RERUNS_NAMED) : names;
        int more = names.size() - shown.size();
        if (more > 0)
            return String.join(", ", shown) + " and " + more + " more " + (more == 1 ? "suite" : "suites");
        if (shown.size() == 1)
            return shown.get(0);

        return String.join(", ", shown.subList(0, shown.size() - 1)) + " and " + shown.get(shown.size() - 1);
    }

    private static String shortSha(String sha) {
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    /**
     * The caveats as a key telling two verdicts of one revision apart, in the words of the first release that posted
     * visas under such keys: the key never follows the words {@link #of} shows, so a visa an older release posted
     * still matches, and no second visa of the same verdict goes out when the words change. The broken suites'
     * causes are left out, as TeamCity words them with the numbers of each run.
     */
    public static List<String> keyOf(AnalysisResult r) {
        Gaps g = Gaps.of(r);
        List<String> out = new ArrayList<>(g.upstream());
        if (g.neverRan() > 0)
            out.add("the RunAll was interrupted — " + g.neverRan() + " suite(s) never ran");
        if (g.broken() > 0)
            out.add(g.broken() + " suite(s) have no reliable result (" + UNNAMED_CAUSES + ")");
        if (g.shrunk() > 0)
            out.add(g.shrunk() + " suite(s) ran far fewer tests than the same suites on " + comparisonBranch(r));
        if (!r.missingBaselineSuites().isEmpty())
            out.add("No comparable run on " + comparisonBranch(r));
        if (g.unchecked() > 0)
            out.add(g.unchecked() + " failed test(s) could not be checked (TeamCity errors)");
        else if (g.incomplete())
            out.add(TEAMCITY_ERRORS);
        if (g.live())
            out.add(NEWER_RUN_GOING);
        if (!r.otherCodeRuns().isEmpty())
            out.add("mixed run — suites re-ran on other commits than the rest of the RunAll");

        return out;
    }

    private static String suites(int n) {
        return n + (n == 1 ? " suite" : " suites");
    }

    /**
     * What a run left uncovered, counted once for {@link #of} and {@link #keyOf}: the caveats of the failed runs
     * other suites needed, how many suites never ran for other reasons, how many are broken and why, how many ran
     * far fewer tests than master, how many failed tests went unchecked, whether other TeamCity lookups failed, and
     * whether a newer run is still going.
     */
    private record Gaps(List<String> upstream, int neverRan, int broken, List<BrokenGroup> causes, int shrunk,
        int unchecked, boolean incomplete, boolean live) {
        static Gaps of(AnalysisResult r) {
            List<BrokenGroup> groups = BrokenGroup.of(r);
            List<BrokenGroup> upstreams = groups.stream().filter(g -> g.upstream() != null).toList();
            int keptFromRunning = upstreams.stream().mapToInt(g -> g.cancelled().size()).sum();
            List<BrokenGroup> causes = groups.stream().filter(g -> g.upstream() == null).toList();

            return new Gaps(upstreams.stream().map(BrokenGroup::caveat).toList(),
                r.interrupted() ? Math.max(0, r.canceledSuites() - keptFromRunning) : 0,
                causes.stream().mapToInt(g -> g.suites().size()).sum(), causes, r.shrunkSuites().size(),
                r.unverified().size(), r.incompleteSince() > 0 && r.unverified().isEmpty(), r.live());
        }
    }

    /** "60× ci2 glitch: artifacts unavailable; execution timeout; …": the groups' causes, the most common first. */
    private static String causesOf(List<BrokenGroup> groups, String target) {
        String shown = groups.stream().limit(CAUSES_SHOWN)
            .map(g -> (g.suites().size() > 1 ? g.suites().size() + "× " : "") + causeOf(g, target))
            .collect(Collectors.joining("; "));

        return groups.size() > CAUSES_SHOWN ? shown + "; …" : shown;
    }

    private static String causeOf(BrokenGroup g, String target) {
        String cause = switch (g.kind()) {
            case ARTIFACTS -> "ci2 glitch: artifacts unavailable";
            case UPSTREAM -> "a run they need failed";
            case PROBLEM -> "ran fewer tests than on master".equals(g.title()) && !"master".equals(target)
                ? "ran fewer tests than on " + target : g.title();
        };

        return cause.length() > CAUSE_CHARS ? cause.substring(0, CAUSE_CHARS - 1) + "…" : cause;
    }

    /** How many suites an interrupted RunAll never ran, those a failed run kept from running aside. */
    public static int neverRan(AnalysisResult r) {
        return Gaps.of(r).neverRan();
    }

    /** The caveat of a run the PR's head has since moved past by {@code commits} commits. */
    public static String pushedSince(int commits) {
        return commits + (commits == 1 ? " commit" : " commits") + " pushed since this run — it tested older code";
    }

    /** The caveat of a run the PR's head has since moved past by a count not known yet. */
    public static String headMoved() {
        return "new commits pushed since this run — it tested older code";
    }

    /** Results saved before the target was recorded were compared with the default branch. */
    public static String comparisonBranch(AnalysisResult r) {
        return r.targetBranch() == null ? "master" : r.targetBranch();
    }

    /** Whether the run covers enough for an empty blocker list to mean something. */
    public static boolean proven(AnalysisResult r) {
        return of(r, null).isEmpty() && r.nonSuitedClasses().isEmpty();
    }

    /** The run's only gaps are broken suites with the same problem kind last read on master. */
    public static boolean onlyMasterFailures(AnalysisResult r, MasterSuites masters) {
        Gaps gaps = Gaps.of(r);
        return !r.outdatedRules() && r.incompleteSince() == 0 && r.missingBaselineSuites().isEmpty()
            && r.nonSuitedClasses().isEmpty() && r.blockers().isEmpty()
            && r.watch().isEmpty() && gaps.broken() > 0 && gaps.upstream().isEmpty() && gaps.neverRan() == 0
            && gaps.shrunk() == 0 && gaps.unchecked() == 0 && !gaps.live() && r.otherCodeRuns().isEmpty()
            && gaps.causes().stream().allMatch(g -> g.suites().stream().allMatch(s -> MasterSuites.brokenLikeTarget(r, masters, g, s)));
    }

    /**
     * How the verdict stands, by the one rule the PR list's tick, the page's head, the visa and the PR comment follow.
     * {@code commitsAhead} is how far the PR's head has moved past the run; null when not checked (and the run is then
     * taken for the PR's code), negative when checking failed.
     */
    public static Standing standing(AnalysisResult r, Integer commitsAhead) {
        Code code = commitsAhead == null || commitsAhead == 0 ? Code.CURRENT
            : commitsAhead > 0 ? Code.OLD : Code.UNKNOWN;

        return standing(r.blockers().size(), r.watch().size(), proven(r), code);
    }

    private static Standing standing(int blockers, int watch, boolean covered, Code code) {
        if (blockers > 0)
            return Standing.BLOCKERS;
        if (watch > 0)
            return Standing.WATCH;
        if (!covered)
            return Standing.UNPROVEN;

        return switch (code) {
            case CURRENT -> Standing.CLEAN;
            case OLD -> Standing.OLD_CODE;
            case UNKNOWN -> Standing.UNKNOWN_CODE;
        };
    }

    /** Whether the run tested the code the PR has now, as far as the caller knows. */
    private enum Code {
        CURRENT, OLD, UNKNOWN
    }

    /** How a verdict stands at a glance: the PR list's badge, the page's head, the visa and the PR comment say it. */
    public enum Standing {
        /** It has blockers. */
        BLOCKERS,

        /** No blockers, but tests started failing on its code: a re-run decides. */
        WATCH,

        /** No blockers or tests to watch, but the run cannot prove the PR clean (see {@link #of}). */
        UNPROVEN,

        /** A clean run of code the PR has since moved on from. */
        OLD_CODE,

        /** A clean run, but whether it ran the PR's current code is not known. */
        UNKNOWN_CODE,

        /** What the page calls "No blockers": the only standing that earns the green tick. */
        CLEAN
    }

    /**
     * What the PR list keeps of a verdict: enough to badge it. {@code covered} is whether the run covers enough for
     * an empty blocker list to mean something, {@code revision} the code it ran, null when unknown.
     */
    public record Glance(int blockers, int watch, boolean covered, String revision, String targetBranch) {
        public Glance(int blockers, int watch, boolean covered, String revision) {
            this(blockers, watch, covered, revision, "master");
        }

        public static Glance of(AnalysisResult r) {
            return new Glance(r.blockers().size(), r.watch().size(), proven(r), r.revision(), r.targetBranch());
        }

        /**
         * How the verdict stands for a PR whose head is {@code head}, null when unknown. The green tick in the list
         * once ignored tests to watch (PRs 13583, 13577 and 13389) and commits pushed since the run (7 of 13 ticks
         * on prod).
         */
        public Standing against(String head) {
            Code code = revision == null || head == null ? Code.UNKNOWN
                : revision.equalsIgnoreCase(head) ? Code.CURRENT : Code.OLD;

            return standing(blockers, watch, covered, code);
        }
    }
}
