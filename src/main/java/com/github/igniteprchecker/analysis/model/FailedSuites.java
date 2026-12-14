package com.github.igniteprchecker.analysis.model;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The failed suites of an Ignite RunAll verdict that a partial re-run may retry, one entry per TeamCity build type.
 * Shrunk suites and suites cancelled by a person stay out: a shrunk passing suite can reflect intentional test removal,
 * and a user cancellation was deliberate.
 */
public final class FailedSuites {
    private FailedSuites() {
    }

    public static List<String> of(AnalysisResult result) {
        return of(result, null);
    }

    /**
     * Eligible failed suites when retrying on {@code headSha} (or on the verdict's own state when {@code headSha} is
     * null). A leaf suite that failed to compile or failed code checks becomes eligible once {@code headSha} has moved
     * past that suite's last tested commit, whereas an upstream build failure with dependent victims still needs
     * {@code RunAll}.
     */
    public static List<String> of(AnalysisResult result, String headSha) {
        Set<String> suites = new LinkedHashSet<>();
        result.blockers().forEach(test -> suites.add(test.suite()));
        result.watch().forEach(test -> suites.add(test.suite()));
        List<BrokenGroup> groups = result.brokenGroups();
        suites.addAll(BrokenGroup.rerunSuites(groups));
        if (isCommit(headSha)) {
            for (BrokenGroup g : groups) {
                if (g.kind() == BrokenGroup.Kind.UPSTREAM) {
                    if (g.root() != null && g.suites().isEmpty() && g.cancelled().isEmpty()
                        && g.root().needsCodeFix() && headMovedPast(result, g.root().suite(), headSha))
                        suites.add(g.root().suite());
                }
                else {
                    for (BrokenSuite s : g.suites()) {
                        if (s.needsCodeFix() && !s.keptFromRunning() && headMovedPast(result, s.suite(), headSha))
                            suites.add(s.suite());
                    }
                }
            }
        }
        result.cancelledSuites().stream()
            .filter(c -> c.byTeamCity() && c.failedUpstream() == null)
            .forEach(c -> suites.add(c.suite()));

        // A suite can report failed tests before it breaks. The reason it broke still rules out a retry on the same code.
        result.brokenSuites().stream()
            .filter(s -> s.keptFromRunning()
                || s.needsCodeFix() && (hasUpstreamVictims(groups, s.suite()) || !headMovedPast(result, s.suite(), headSha)))
            .forEach(s -> suites.remove(s.suite()));
        result.cancelledSuites().stream()
            .filter(c -> !c.byTeamCity() || c.failedUpstream() != null)
            .forEach(c -> suites.remove(c.suite()));

        return suites.stream().filter(s -> s != null && !s.isBlank()).toList();
    }

    public static boolean isCommit(String sha) {
        return sha != null && sha.matches("[0-9a-fA-F]{40}");
    }

    public static String suiteRevision(AnalysisResult result, String suite) {
        if (suite != null) {
            for (RunRef ref : result.otherCodeRuns()) {
                if (suite.equals(ref.suite()) && ref.revision() != null && !ref.revision().isBlank())
                    return ref.revision();
            }
        }

        return result.revision();
    }

    public static boolean headMovedPast(AnalysisResult result, String suite, String headSha) {
        String tested = suiteRevision(result, suite);

        return isCommit(headSha) && isCommit(tested) && !headSha.equalsIgnoreCase(tested);
    }

    private static boolean hasUpstreamVictims(List<BrokenGroup> groups, String suite) {
        return suite != null && groups.stream().anyMatch(g -> g.kind() == BrokenGroup.Kind.UPSTREAM
            && g.root() != null && suite.equals(g.root().suite())
            && (!g.suites().isEmpty() || !g.cancelled().isEmpty()));
    }

    /** Whether a finished, unmerged, complete RunAll has a known base commit so failed suites can be retried. */
    public static boolean ready(AnalysisResult result) {
        return !result.live() && result.finishedAt() > 0 && result.mergedAt() == 0
            && result.incompleteSince() == 0 && isCommit(result.revision());
    }

    /** Whether the RunAll is {@link #ready} and all its suites ran on the same commit. */
    public static boolean complete(AnalysisResult result) {
        return ready(result) && result.otherCodeRuns().isEmpty();
    }
}
