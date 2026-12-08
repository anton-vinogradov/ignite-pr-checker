package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.TestVerdict.FilterReason;

/**
 * What the classifier reads from a selection of a test's runs (see {@link RunHistory}).
 *
 * @param runs        how many runs had a result.
 * @param fails       how many of them failed.
 * @param greenStreak how many of the newest runs in a row passed.
 * @param failStreak  how many of the newest runs in a row failed.
 * @param failingPrs  for runs on PR branches, how many different PRs failed the test; 0 for master.
 */
record HistoryStats(int runs, int fails, int greenStreak, int failStreak, int failingPrs) {
    /** Use the same threshold as the master board, restricted to the runs considered for this PR. */
    FilterReason masterFailure() {
        if (runs < 2)
            return FilterReason.MASTER_FAILURE;

        return FlakyStats.alwaysFailing(runs, failStreak) ? FilterReason.MASTER_FAILING : FilterReason.MASTER_FLAKY;
    }
}
