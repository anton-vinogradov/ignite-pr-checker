package com.github.igniteprchecker.analysis.model;

/** The target branch's suite build and the number of cases added there after the PR diverged. */
public record TargetAddition(String suiteName, long suiteBuildId, int addedTests) {
}
