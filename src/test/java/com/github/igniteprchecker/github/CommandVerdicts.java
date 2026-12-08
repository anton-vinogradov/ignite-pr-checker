package com.github.igniteprchecker.github;

import static org.mockito.Mockito.when;

import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.VisaService;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.List;
import java.util.Optional;

/** A finished RunAll of an open PR, with a matching fresh analysis and head revision. */
final class CommandVerdicts {
    static final String SHA = "a".repeat(40);

    static final VisaService VISAS = new VisaService(new TeamcityProperties("https://ci2.example/"),
        "https://checker.example");

    static AnalysisResult clean(int pr, long id) {
        return verdict(pr, id, List.of());
    }

    static AnalysisResult verdict(int pr, long id, List<TestVerdict> blockers) {
        return new AnalysisResult(pr, id, "pull/" + pr + "/head", 1, blockers, List.of(), List.of(), List.of(),
            List.of(), 140, 1, false, 0, false, 0, 0, 0, 1, 0, List.of(), List.of(), List.of(), 0, SHA, 0);
    }

    static void finished(GithubClient github, TcClient tc, BlockerAnalyzer analyzer, String token, int pr,
        TcModel.Build build) {
        when(tc.getBuildState(token, build.id())).thenReturn(build);
        when(tc.findRunAllBuildForPr(token, pr)).thenReturn(Optional.of(build));
        when(analyzer.analyzeAfterNow(token, pr, build.id())).thenReturn(clean(pr, build.id()));
        when(github.pullState(pr)).thenReturn(Optional.of(new GithubClient.PullState("PR", true, false, 0, SHA)));
    }
}
