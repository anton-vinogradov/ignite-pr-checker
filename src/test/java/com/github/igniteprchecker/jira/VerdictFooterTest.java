package com.github.igniteprchecker.jira;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.analysis.BrokenRuns;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.TeamcityProperties;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The PR comment and the JIRA visa say "1 run", "blockers" and "no result", and nothing in them said where those
 * words are explained. Every verdict links the glossary. GitHub keeps help in a collapsed section.
 */
class VerdictFooterTest {
    private static final int PR = 13575;

    private static final String GLOSSARY =
        "https://github.com/anton-vinogradov/ignite-pr-checker/blob/main/docs/features.md#verdict-glossary";

    private static final String COMMANDS =
        "https://github.com/anton-vinogradov/ignite-pr-checker/blob/main/docs/features.md#working-from-the-pr-commands";

    private final VisaService visas = new VisaService(new TeamcityProperties("https://ci2.example/"),
        "https://checker.example");

    @Test
    void aCleanVerdictLinksTheGlossary() {
        assertEndsWithTheLink(PR, result(List.of()));
    }

    @Test
    void aVerdictWithBlockersLinksTheGlossaryAfterItsTagLegend() {
        TestVerdict blocker = new TestVerdict(1L, "org.apache.ignite.ClientReconnectTest.testReconnect",
            "IgniteTests24Java8_Cache", 9002L, "Cache", null, true, false, "failed the only run on this branch", "F", 1,
            List.of(TestVerdict.Doubt.ONE_RUN));

        assertEndsWithTheLink(PR, result(List.of(blocker)));
        assertThat(visas.composeMarkdown(PR, result(List.of(blocker))))
            .contains("</sub>\n\n<sub>RunAll [9001](https://ci2.example/build/9001) · Compared with master</sub>\n\n<details>");
    }

    @Test
    void settingsHelpGoesInTheSameCollapsedSectionAsCommands() {
        String body = visas.composeMarkdown(PR, result(List.of()), null, null, true);

        assertThat(body).containsOnlyOnce("<details>").containsOnlyOnce(COMMANDS).containsOnlyOnce(GLOSSARY)
            .containsOnlyOnce("docs/features.md#personal-settings").endsWith("</details>");
        assertThat(body.indexOf("<details>")).isGreaterThan(body.indexOf("RunAll [9001]"));
        assertThat(body.indexOf("#personal-settings")).isGreaterThan(body.indexOf("</summary>"));
    }

    /** A failed Build is the whole verdict: nothing else ran, and the verdict stops right after it. */
    @Test
    void aFailedBuildLinksTheGlossaryToo() {
        assertEndsWithTheLink(BrokenRuns.PR_13583, BrokenRuns.buildFailed(false));
    }

    private void assertEndsWithTheLink(int pr, AnalysisResult r) {
        assertThat(visas.composeMarkdown(pr, r))
            .endsWith("[All PR commands](" + COMMANDS + ") · [Verdict glossary](" + GLOSSARY + ")\n\n</details>")
            .doesNotContain("#personal-settings")
            .containsOnlyOnce(COMMANDS)
            .containsOnlyOnce(GLOSSARY);
        assertThat(visas.compose(pr, r))
            .endsWith(" · [glossary|" + GLOSSARY + "]_")
            .doesNotContain(COMMANDS)
            .containsOnlyOnce(GLOSSARY);
    }

    private static AnalysisResult result(List<TestVerdict> blockers) {
        return new AnalysisResult(PR, 9001L, "pull/13575/head", System.currentTimeMillis(), blockers, List.of(),
            List.of(), List.of(), List.of(), 140, 1, false, 0, false, 0, 0, 0, 1, 0);
    }
}
