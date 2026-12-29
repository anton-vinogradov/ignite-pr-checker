package com.github.igniteprchecker.analysis.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A suite that ran far FEWER tests in this PR than the same suite runs on master (or in the PR's initial RunAll when
 * the target branch has no baseline count for the suite). Tests that never ran can't fail, so such a suite can look
 * green while silently skipping half its coverage — a broken suite class, an excluded package, a hang that ended the
 * run early. Not automatically a defect (a PR may remove tests on purpose), but never something to discover after the
 * merge.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ShrunkSuite(String suite, String suiteName, long suiteBuildId, int tests, int baseline, int dropPct,
    @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean fromInitialRun) {
    public ShrunkSuite(String suite, String suiteName, long suiteBuildId, int tests, int baseline, int dropPct) {
        this(suite, suiteName, suiteBuildId, tests, baseline, dropPct, false);
    }
}
