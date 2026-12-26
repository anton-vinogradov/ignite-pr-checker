package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.analysis.AbandonedTestsCheck;
import com.github.igniteprchecker.analysis.PrTestRuns;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.PrTests.SuiteCheck.State;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.jira.VisaService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * When Ignite's own abandoned-tests check names test classes in no suite, the PR comment and the JIRA visa report that
 * fact and suggest checking the cause instead of marking the PR clean.
 */
class NotInAnySuiteVerdictTest {
    private static final int PR = 13335;

    private static final String JOB = "https://github.com/apache/ignite/actions/runs/18001/job/51234567890";

    private final PrTestRuns prTests = mock(PrTestRuns.class);

    private final VisaService visas = new VisaService(new TeamcityProperties("https://ci2.example/"),
        "https://checker.example", new GithubProperties("apache/ignite", null, 300), prTests, null);

    @Test
    void theCommentAndTheVisaNameTheClassesInNoSuite() {
        when(prTests.notInAnySuite(PR)).thenReturn(Optional.of(new AbandonedTestsCheck.Outcome(State.FAILED,
            "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b", JOB, null,
            List.of("org.apache.ignite.ssl.SslContextReloadTest", "org.apache.ignite.internal.ssl.SslRenewalTest"),
            true)));

        String md = visas.composeMarkdown(PR, clean(), null, null);
        String wiki = visas.compose(PR, clean(), null, null);

        assertThat(md).startsWith("⚠️ **No blockers found, 2 test classes are in no test suite** · ")
            .contains("\n\n⚠️ **2 test classes are in no test suite**: `SslContextReloadTest`, `SslRenewalTest` "
                + "([Ignite's abandoned-tests check](" + JOB + ") on `9a8b7c6`). Add each to a test suite or check "
                + "whether it was excluded on purpose.\n\n<sub>")
            .doesNotContain("CI never runs");
        assertThat(wiki).contains("(!) *No blockers found, 2 test classes are in no test suite*")
            .doesNotContain("(/) *No blockers*", "CI never runs")
            .contains("\n\n(!) *2 test classes are in no test suite*: {{SslContextReloadTest}}, {{SslRenewalTest}} "
                + "([Ignite's abandoned-tests check|" + JOB + "] on {{9a8b7c6}}). Add each to a test suite or check "
                + "whether it was excluded on purpose.\n\n_RunAll ");
        assertThat(PrCommands.readsAsCommand(md)).isFalse();
    }

    @Test
    void testedCommitShaIsCheckedInsteadOfCurrentHead() {
        String testedSha = "1111111111111111111111111111111111111111";
        when(prTests.notInAnySuite(PR, "master", testedSha)).thenReturn(Optional.of(new AbandonedTestsCheck.Outcome(
            State.FAILED, testedSha, JOB, null, List.of("org.apache.ignite.ssl.SslRenewalTest"), true)));

        String wiki = visas.compose(PR, clean(), null, testedSha);

        assertThat(wiki).contains("ignite?pr=13335", "1 test class is in no test suite", "on {{1111111}}");
    }

    @Test
    void oneClassIsTalkedOfAsOne() {
        when(prTests.notInAnySuite(PR)).thenReturn(Optional.of(new AbandonedTestsCheck.Outcome(State.FAILED,
            "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b", null, null,
            List.of("org.apache.ignite.ssl.SslContextReloadTest"), true)));

        assertThat(visas.composeMarkdown(PR, clean(), null, null)).contains("⚠️ **1 test class is in no test suite**: "
            + "`SslContextReloadTest` (Ignite's abandoned-tests check on `9a8b7c6`). Add it to a test suite or check "
            + "whether it was excluded on purpose.").doesNotContain("CI never runs");
    }

    @Test
    void nothingIsAddedWhenTheCheckNamesNoClass() {
        when(prTests.notInAnySuite(PR)).thenReturn(Optional.empty());
        VisaService without = new VisaService(new TeamcityProperties("https://ci2.example/"), "https://checker.example");

        assertThat(visas.composeMarkdown(PR, clean(), null, null)).isEqualTo(without.composeMarkdown(PR, clean(),
            null, null));
        assertThat(visas.compose(PR, clean(), null, null)).isEqualTo(without.compose(PR, clean(), null, null));
    }

    private static AnalysisResult clean() {
        return new AnalysisResult(PR, 9389046L, "pull/13335/head", 0, List.of(), List.of(), List.of(), List.of(),
            List.of(), 140, 7, false, 0, false, 0, 0, 0, 0, 0);
    }
}
