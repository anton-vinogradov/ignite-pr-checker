package com.github.igniteprchecker.analysis.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * A suite that FAILED without producing a single failed test — the run broke before/without testing
 * (compilation error, execution timeout, agent crash, failed snapshot dependency). Such suites are
 * invisible to the failed-test analysis, so they are surfaced separately: an all-green verdict with
 * a broken suite would be a lie.
 *
 * <p>{@code tests}/{@code baseline} are how many tests it did run against master's count for the
 * same suite (0 when unknown). A hung or crashed suite usually runs a fraction of them, and that
 * shortfall belongs under its cause — on its own it would read as "tests disappeared" and hide the
 * timeout that actually caused it.
 *
 * <p>{@code problemTypes} are TeamCity's types of its problems, as {@code problems} describe them.
 * {@code failedUpstream} is the run it needed that failed, null when every run it needed passed: such a suite
 * usually never got to run, and only that run tells why. {@code compileError} is derived: written for the page,
 * never read back.
 */
@JsonIgnoreProperties(value = "compileError", allowGetters = true)
public record BrokenSuite(String suite, long suiteBuildId, String suiteName, List<String> problems,
    int tests, int baseline, List<String> problemTypes, Upstream failedUpstream, boolean codeError) {
    /** TeamCity's problem type of a suite it could not hand the artifacts of a run it needs. */
    private static final String ARTIFACTS = "ARTIFACT_DEPENDENCY_ERROR";

    public BrokenSuite {
        problemTypes = problemTypes == null ? List.of() : problemTypes;
    }

    public BrokenSuite(String suite, long suiteBuildId, String suiteName, List<String> problems,
        int tests, int baseline, List<String> problemTypes, Upstream failedUpstream) {
        this(suite, suiteBuildId, suiteName, problems, tests, baseline, problemTypes, failedUpstream, false);
    }

    /** A broken suite whose problem types and upstream are not known, in the shape callers used before they were. */
    public BrokenSuite(String suite, long suiteBuildId, String suiteName, List<String> problems, int tests,
        int baseline) {
        this(suite, suiteBuildId, suiteName, problems, tests, baseline, List.of(), null, false);
    }

    /** Marks a build step whose tested commit also failed Ignite's GitHub code/style check. */
    public BrokenSuite withCodeError() {
        return codeError ? this : new BrokenSuite(suite, suiteBuildId, suiteName, problems, tests, baseline,
            problemTypes, failedUpstream, true);
    }

    /**
     * Whether TeamCity could not hand it the artifacts of a run it needs. A verdict kept by an older release has
     * no types: TeamCity's own message tells then.
     */
    public boolean artifactsUnavailable() {
        return problemTypes.contains(ARTIFACTS)
            || problems != null && problems.stream().anyMatch(p -> p.startsWith("Failed to resolve artifacts"));
    }

    /** Whether it failed to compile: no re-run of the same code gets past that. */
    @JsonProperty("compileError")
    public boolean compileError() {
        return problemTypes.contains("TC_COMPILATION_ERROR")
            || problems != null && problems.contains("compilation error");
    }

    /** Whether no re-run of the same code gets past its failure: compilation or Ignite's code/style checks failed. */
    public boolean needsCodeFix() {
        return compileError() || codeError;
    }

    /**
     * "ran 33 of master's 67 tests": how far it got, to say after its problems; null when it ran them all, how many
     * is not known, or that is all its problems say (see {@link #ran}).
     */
    public String shortfall() {
        return onlyShortfall() ? null : ran(tests, baseline);
    }

    /** Whether its one problem is its shortfall: TeamCity named nothing but its own count of the tests. */
    public boolean onlyShortfall() {
        String ran = ran(tests, baseline);

        return ran != null && problems != null && problems.equals(List.of(ran));
    }

    /**
     * "ran 33 of master's 67 tests", the problem of a suite whose only problem TeamCity named was this count; null
     * when it ran them all or how many is not known.
     */
    public static String ran(int tests, int baseline) {
        return tests > 0 && baseline > tests ? "ran " + tests + " of master's " + baseline + " tests" : null;
    }

    /** Only the checker's own test-count message has an inferred comparison branch. */
    public String forTarget(String message, String target) {
        if (message == null || target == null || "master".equals(target))
            return message;
        if ("ran fewer tests than on master".equals(message))
            return "ran fewer tests than on " + target;
        if (!message.equals(ran(tests, baseline)))
            return message;
        return "ran " + tests + " of " + baseline + " tests on " + target;
    }

    /** Whether it says it failed only because a run it needed failed, which run not known. */
    public boolean failedDependency() {
        return problems != null && problems.contains("failed dependency");
    }

    /**
     * Whether it ran no test because a run it needed failed. TeamCity can run a suite past a failed dependency and
     * add a problem; one that ran tests then ran, and broke its own way.
     */
    public boolean keptFromRunning() {
        return tests == 0 && (failedUpstream != null || failedDependency());
    }
}
