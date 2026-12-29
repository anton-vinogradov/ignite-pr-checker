package com.github.igniteprchecker.analysis.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Verified wave-0 to latest suite transition within one analysed RunAll chain: {@code initialBuildId} is the suite
 * build in the chain itself, and {@code latestBuildId} is the newest finished re-run of that suite counted in this
 * verdict ({@code latestBuildId > initialBuildId}). Optional test counts are null when TeamCity did not supply them, so
 * callers never invent zero for an unknown count. Reasons use only safe public problem categories.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SuiteChange(
    String suite,
    String suiteName,
    long initialBuildId,
    Outcome initialOutcome,
    String initialReason,
    Integer initialFailed,
    long latestBuildId,
    Outcome latestOutcome,
    String latestReason,
    Integer latestTotal,
    Integer latestPassed,
    Integer latestIgnored,
    Integer latestFailed,
    String latestRevision
) {
    public enum Outcome {
        PASSED,
        NO_BLOCKERS,
        FAILED_TESTS,
        BROKEN,
        SHRUNK,
        CANCELLED,
        UNSTABLE
    }

    public SuiteChange forPublicReport(String normalizedName, String verifiedRevision) {
        return new SuiteChange(null, normalizedName, initialBuildId, initialOutcome, initialReason, initialFailed,
            latestBuildId, latestOutcome, latestReason, latestTotal, latestPassed, latestIgnored, latestFailed,
            verifiedRevision);
    }

    public static String shrunkText(ShrunkSuite s, String targetBranch) {
        return s.fromInitialRun()
            ? shrunkFromInitialText(s.tests(), s.baseline())
            : shrunkText(s.tests(), s.baseline(), targetBranch);
    }

    public static String shrunkFromInitialText(int tests, int baseline) {
        return "ran " + tests + " of the initial run's " + baseline + " tests";
    }

    public static String shrunkText(int tests, int baseline, String targetBranch) {
        String target = targetBranch == null || targetBranch.isBlank() ? "master" : targetBranch;
        return "master".equals(target)
            ? "ran " + tests + " of master's " + baseline + " tests"
            : "ran " + tests + " of " + baseline + " tests on " + target;
    }

    /** Only publish known safe categories so raw TeamCity checkout details never reach public reports. */
    public static String safeCause(BrokenSuite s, String targetBranch) {
        if (s == null)
            return null;
        String target = targetBranch == null || targetBranch.isBlank() ? "master" : targetBranch;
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
}
