package com.github.igniteprchecker.analysis.model;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** The Blockers and Broken suites actions together, with one entry per TeamCity build type. */
public final class FailedSuites {
    private FailedSuites() {
    }

    public static List<String> of(AnalysisResult result) {
        Set<String> suites = new LinkedHashSet<>();
        result.blockers().forEach(test -> suites.add(test.suite()));
        suites.addAll(BrokenGroup.rerunSuites(result.brokenGroups()));
        // A suite can report failed tests before it breaks. The reason it broke still rules out a retry.
        result.brokenSuites().stream().filter(s -> s.compileError() || s.keptFromRunning())
            .forEach(s -> suites.remove(s.suite()));
        result.cancelledSuites().forEach(s -> suites.remove(s.suite()));

        return suites.stream().filter(s -> s != null && !s.isBlank()).toList();
    }

    public static boolean complete(AnalysisResult result) {
        return !result.live() && result.finishedAt() > 0 && result.mergedAt() == 0
            && result.incompleteSince() == 0 && result.otherCodeRuns().isEmpty()
            && result.revision() != null && result.revision().matches("[0-9a-f]{40}");
    }
}
