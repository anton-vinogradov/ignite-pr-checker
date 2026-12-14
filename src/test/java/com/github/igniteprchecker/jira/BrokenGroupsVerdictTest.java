package com.github.igniteprchecker.jira;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.analysis.BrokenRuns;
import com.github.igniteprchecker.analysis.Caveats;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.CancelledSuite;
import com.github.igniteprchecker.config.TeamcityProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.junit.jupiter.api.Test;

/**
 * The PR comment of 13583, whose Build failed, read "8 suite(s) have no reliable result (compilation error, timeout,
 * crash)" and listed the Build fifth among its victims, as "- > Build", which GitHub draws as a quote; the comment of
 * 13655 listed 60 suites hit by one ci2 glitch line by line. The verdict groups suites by cause and keeps a link to
 * every run, even when the reader has to expand a long group.
 */
class BrokenGroupsVerdictTest {
    private final VisaService visas = new VisaService(
        new TeamcityProperties("https://ci2.ignite.apache.org/"), "https://ignite-pr-checker.is-a.dev");

    @Test
    void aFailedBuildIsTheWholeVerdict() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13583, BrokenRuns.buildFailed(false));

        assertThat(md).startsWith("""
            🛑 **No verdict: Build failed** · [current report](https://ignite-pr-checker.is-a.dev/ignite?pr=13583)

            - [Build](https://ci2.ignite.apache.org/build/9384622): non-zero exit code
            - Did not run: [Platform .NET (Core Linux)](https://ci2.ignite.apache.org/build/9384701), """)
            .containsOnlyOnce("build/9384622)")
            .containsSubsequence(tc("Platform .NET (Windows)", 9384705), "<details><summary>140 more suites</summary>",
                tc("Platform .NET (Windows) 2", 9384706), tc("Cache 1", 9384801), tc("Cache 137", 9384937))
            .endsWith("""
            </details>

            **Next:** run RunAll again (or re-run Build first to check).

            <sub>RunAll [9384769](https://ci2.ignite.apache.org/build/9384769) · Compared with master</sub>""" + VisaService.HELP);
        assertThat(md).doesNotContain("- > Build", "compilation error, timeout, crash", "never ran", "No blockers");
    }

    @Test
    void whenTheBuildFailsAgainTheLinkOpensTheFailureInTheVerdict() {
        AnalysisResult first = BrokenRuns.buildFailed(false);
        BrokenSuite rerun = new BrokenSuite(BrokenRuns.BUILD, 9386000, "> Build", List.of("timeout"), 0, 0);
        List<BrokenSuite> suites = new ArrayList<>(first.brokenSuites());
        suites.set(0, rerun);

        assertThat(visas.composeMarkdown(first.prNumber(), BrokenRuns.withBroken(first, suites)))
            .containsOnlyOnce(tc("Build", 9386000) + ": timeout").doesNotContain("build/9384622)");
    }

    @Test
    void theVisaStartsWithTheFailedBuildToo() {
        String wiki = visas.compose(BrokenRuns.PR_13583, BrokenRuns.buildFailed(true));

        assertThat(wiki).startsWith("(x) *No verdict: Build failed* — Ignite PR Checker · "
            + "[current report for PR 13583|https://ignite-pr-checker.is-a.dev/"
            + "ignite?pr=13583]\n\n- Build: compilation error\n- Did not run: ")
            .contains("Platform .NET (Windows) and 140 more", "*Next:* fix the build and run RunAll again.")
            .doesNotContain("<details>", "build/9384622");
    }

    @Test
    void aBuildThatPassedOnARerunLeavesARunAllToDo() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13583, BrokenRuns.buildPassedOnRerun());

        assertThat(md).startsWith("⚠️ **No blockers found, 145 suites never ran** · ")
            .containsOnlyOnce(tc("Build", 9384622))
            .contains("\n\n" + tc("Build", 9384622) + " failed in this run and passed on a re-run since — "
                + "145 suites that need it never ran:\n- Did not run: " + tc("Platform .NET (Core Linux)", 9384701) + ", ")
            .contains("**Next:** run RunAll again: the suites that never ran need it.")
            .doesNotContain("- Build:", "RunAll was interrupted");
    }

    /** One cause for all 60 suites. The last 55 links still work inside the collapsed group. */
    @Test
    void theArtifactGlitchIsOneGroupWithAllItsLinks() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13655, BrokenRuns.artifactsGlitch());

        assertThat(visas.compose(BrokenRuns.PR_13655, BrokenRuns.artifactsGlitch()))
            .startsWith("(!) *No blockers found, 64 suites need a re-run* — ")
            .contains("\n\n- ci2 glitch: artifacts unavailable (60 suites): ");

        assertThat(md)
            .startsWith("⚠️ **No blockers found, 64 suites need a re-run** · ")
            .contains("**Next:** re-run the 64 suites above.\n")
            .containsOnlyOnce("ci2 glitch: artifacts unavailable (60 suites): ")
            .containsSubsequence(tc("Suite 5", 9391165), "<details><summary>55 more suites</summary>",
                tc("Suite 6", 9391166), tc("Suite 60", 9391220), "</details>")
            .contains("- non-zero exit code (2 suites): " + tc("PDS 5", 9391301) + ", " + tc("PDS 6", 9391302) + "\n"
                + "- " + tc("Cache 5", 9391303) + ": execution timeout — ran 12 of master's 35 tests\n"
                + "- " + tc("Basic 3", 9391304) + ": Failed to create temporary custom script file");

        String html = HtmlRenderer.builder().build().render(Parser.builder().build().parse(md));
        for (int i = 1; i <= 60; i++)
            assertThat(html).containsOnlyOnce("<a href=\"https://ci2.ignite.apache.org/build/" + (9391160 + i)
                + "\">Suite " + i + "</a>");
    }

    @Test
    void aCancelledSuiteLinksItsOwnRunOnlyWhenTeamCityGaveItsId() {
        AnalysisResult r = new AnalysisResult(42, 100, "pull/42/head", 1, List.of(), List.of(), List.of(), List.of(),
            List.of(), 0, 0, true, 2, false, 0, 0, 0, 0, 0, List.of(), List.of(
                new CancelledSuite("Cache1", 101, "Cache 1", null, null, true, 0),
                new CancelledSuite("Cache2", 0, "Cache 2", null, null, false, 0)), List.of(), 0);

        assertThat(visas.composeMarkdown(42, r)).contains("- Did not run: " + tc("Cache 1", 101) + ", Cache 2\n")
            .doesNotContain("build/0");
        assertThat(visas.compose(42, r)).doesNotContain("Cache 1", "Cache 2");
    }

    /** TeamCity named only its count of the shortfall, so the shortfall is the suite's one problem: said once. */
    @Test
    void aSuiteWhoseOnlyProblemIsItsShortfallSaysItOnce() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13655, BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(),
            List.of(new BrokenSuite("IgniteTests24Java8_Ml", 9392102L, "Machine Learning",
                List.of("ran 12 of master's 35 tests"), 12, 35))));

        assertThat(md).contains("- [Machine Learning](https://ci2.ignite.apache.org/build/9392102) — ran 12 of master's 35"
            + " tests\n\n");
    }

    /**
     * TeamCity failed Machine Learning and Cache 5 only for their test counts, 12 of master's 35 and 30 of master's
     * 80: the comment said "ran N of master's N tests (2 suites): Machine Learning, Cache 5", with no count anywhere.
     */
    @Test
    void suitesShortOnlyOfTestsKeepTheirOwnCountsInAGroup() {
        AnalysisResult r = BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(), six(i -> new BrokenSuite(
            "IgniteTests24Java8_Ml" + i, i, "Machine Learning " + i, List.of("ran " + (10 + i) + " of master's 35 tests"),
            10 + i, 35)));

        String group = "ran fewer tests than on master (6 suites): Machine Learning 1 (ran 11 of master's 35 tests), "
            + "Machine Learning 2 (ran 12 of master's 35 tests), ";
        int pr = BrokenRuns.PR_13655;
        assertThat(visas.compose(pr, r)).contains("- " + group).doesNotContain("ran N");
        assertThat(visas.composeMarkdown(pr, r)).contains("- ran fewer tests than on master (6 suites): "
            + tc("Machine Learning 1", 1) + " (ran 11 of master's 35 tests), " + tc("Machine Learning 2", 2)
            + " (ran 12 of master's 35 tests), ").doesNotContain("ran N");
    }

    /** Two suites short by the same count: the group's line says the count, and the names do not repeat it. */
    @Test
    void aShortfallTheGroupNamesIsNotRepeatedAfterEachSuite() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13655, BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(),
            six(i -> new BrokenSuite("IgniteTests24Java8_Ml" + i, i, "Machine Learning " + i,
                List.of("ran 12 of master's 35 tests"), 12, 35))));

        assertThat(md).contains("- ran 12 of master's 35 tests (6 suites): " + tc("Machine Learning 1", 1)
            + ", " + tc("Machine Learning 2", 2) + ", ");
    }

    /** Two suites hung the same way, each after its own share of master's tests: neither's numbers fit the other. */
    @Test
    void aGroupLineGivesEachSuiteItsOwnShortfall() {
        String md = visas.composeMarkdown(BrokenRuns.PR_13655, BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(),
            six(i -> new BrokenSuite("IgniteTests24Java8_CacheFailover" + i, i, "Cache (Failover) " + i, List.of(
                "execution timeout", "Number of tests " + 5 * i + " is " + (90 - i) + "% less than " + (60 + i)
                    + " in build #114" + i), 5 * i, 60 + i))));

        assertThat(md)
            .contains("- execution timeout · Number of tests N is N% less than N in build #N (6 suites): "
                + tc("Cache (Failover) 1", 1) + " (ran 5 of master's 61 tests), " + tc("Cache (Failover) 2", 2)
                + " (ran 10 of master's 62 tests), ")
            .doesNotContain("#1141", "#1142");
    }

    @Test
    void releaseBranchShortfallGroupNamesTargetBranchInMarkdown() {
        AnalysisResult release = BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(),
            six(i -> new BrokenSuite("IgniteTests24Java8_Ml" + i, i, "Machine Learning " + i,
                List.of("ran " + (10 + i) + " of master's 35 tests"), 10 + i, 35)))
            .withBaseline("ignite-2.18", List.of(), Set.of(), 0, 0);

        String md = visas.composeMarkdown(BrokenRuns.PR_13655, release);

        assertThat(md).contains("- ran fewer tests than on ignite-2.18 (6 suites):");
    }

    @Test
    void releaseBranchShortfallCaveatNamesTargetBranchOnPage() {
        AnalysisResult release = BrokenRuns.withBroken(BrokenRuns.artifactsGlitch(),
            six(i -> new BrokenSuite("IgniteTests24Java8_Ml" + i, i, "Machine Learning " + i,
                List.of("ran " + (10 + i) + " of master's 35 tests"), 10 + i, 35)))
            .withBaseline("ignite-2.18", List.of(), Set.of(), 0, 0);

        assertThat(Caveats.onPage(release))
            .anySatisfy(c -> assertThat(c).contains("ran fewer tests than on ignite-2.18"));
    }

    private static String tc(String name, long build) {
        return "[" + name + "](https://ci2.ignite.apache.org/build/" + build + ")";
    }

    private static List<BrokenSuite> six(IntFunction<BrokenSuite> suite) {
        return IntStream.rangeClosed(1, 6).mapToObj(suite).toList();
    }
}
