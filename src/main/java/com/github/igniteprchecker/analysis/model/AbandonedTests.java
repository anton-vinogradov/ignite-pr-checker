package com.github.igniteprchecker.analysis.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.igniteprchecker.analysis.AbandonedTestsCheck;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Result of Ignite's check for test classes outside test suites on a tested commit, shared across the PR page,
 * guest reports, the PR list and PR/JIRA publications.
 */
public record AbandonedTests(State state, String sha, String url, List<String> classes, boolean settled,
    @JsonInclude(JsonInclude.Include.NON_NULL) Reason reason) {
    public static final AbandonedTests NOT_APPLICABLE =
        new AbandonedTests(State.NOT_APPLICABLE, null, null, List.of(), true, null);

    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{7,40}");

    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");

    private static final int MAX_CLASSES = 1_000;

    public AbandonedTests(State state, String sha, String url, List<String> classes, boolean settled) {
        this(state, sha, url, classes, settled, null);
    }

    public AbandonedTests {
        state = state == null ? State.NO_DATA : state;
        sha = sha != null && SHA.matcher(sha).matches() ? sha : null;
        url = url != null && url.startsWith("https://github.com/") ? url : null;
        classes = state == State.CLASSES_FOUND && classes != null
            ? classes.stream().filter(c -> c != null && CLASS_NAME.matcher(c).matches()).limit(MAX_CLASSES).toList()
            : List.of();
        if (state == State.CLASSES_FOUND && classes.isEmpty())
            state = State.NO_DATA;
        reason = state == State.NO_DATA ? reason : null;
        if (state == State.CLASSES_FOUND || state == State.NONE_FOUND || state == State.NOT_APPLICABLE)
            settled = true;
        else if (reason != null)
            settled = false;
    }

    public static AbandonedTests noData(String sha, boolean settled) {
        return new AbandonedTests(State.NO_DATA, sha, null, List.of(), settled, null);
    }

    public static AbandonedTests of(AbandonedTestsCheck.Outcome check) {
        if (check == null)
            return noData(null, false);

        return switch (check.state()) {
            case FAILED -> new AbandonedTests(State.CLASSES_FOUND, check.sha(), check.url(), check.classes(), true, null);
            case PASSED -> new AbandonedTests(State.NONE_FOUND, check.sha(), check.url(), List.of(), true, null);
            case NOT_APPLICABLE -> new AbandonedTests(State.NOT_APPLICABLE, check.sha(), null, List.of(), true, null);
            case RUNNING -> new AbandonedTests(State.NO_DATA, check.sha(), check.url(), List.of(), false,
                Reason.RUNNING);
            case SKIPPED, UNKNOWN -> new AbandonedTests(State.NO_DATA, check.sha(), check.url(), List.of(),
                check.settled(),
                AbandonedTestsCheck.AWAITS_APPROVAL.equals(check.reason()) ? Reason.AWAITS_APPROVAL : null);
        };
    }

    public boolean hasClasses() {
        return state == State.CLASSES_FOUND && !classes.isEmpty();
    }

    /** Whether the check gave a substantive answer rather than merely ending a cancelled or failed lookup attempt. */
    public boolean decided() {
        return state == State.CLASSES_FOUND || state == State.NONE_FOUND || state == State.NOT_APPLICABLE;
    }

    public enum State {
        CLASSES_FOUND,
        NONE_FOUND,
        NO_DATA,
        NOT_APPLICABLE
    }

    public enum Reason {
        AWAITS_APPROVAL,
        RUNNING
    }
}
