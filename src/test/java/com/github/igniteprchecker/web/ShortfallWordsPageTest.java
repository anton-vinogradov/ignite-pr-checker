package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * One screen of the PR page said "ran 1 of master's 3 tests" under a broken suite and "ran 467 tests · master runs 861
 * — −46%" under Fewer tests than master. Next to "85 master runs" in the reasons, "master runs 861" reads as 861 runs.
 * Both cards use the broken suite's words.
 */
class ShortfallWordsPageTest {
    @Test
    void theNoteAboutNewTestsBelongsOnlyToTheComparisonThatFoundThem() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const clean = verdict({ standing: 'CLEAN', blockers: [], targetBranch: 'release/<candidate>' });
            page.route('/api/analyze', { body: { ...clean, targetAdditions: [
                { suiteName: 'Cache <4>', suiteBuildId: 9004, addedTests: 240 }
            ] } });
            await page.load('/ignite?pr=13575');
            const note = page.el('targetAdditions').innerHTML;
            page.route('/api/analyze', { body: clean });
            await page.run('analyze')(13575, true);
            report({ note, after: page.text('targetAdditions') });
            """);

        assertThat(out.get("note").asText()).contains(
            "Tests added to release/&lt;candidate&gt; after the branches diverged",
            "<a href=\"https://ci2.example/build/9004\">Cache &lt;4&gt;</a> (240)")
            .doesNotContain("<candidate>", "<4>", "Rerun");
        assertThat(out.get("after").asText()).isEmpty();
    }

    @Test
    void bothCardsSayTheShortfallInOneForm() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/analyze', { body: verdict({
                brokenSuites: [{ suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9003,
                    problems: ['execution timeout'], tests: 1, baseline: 3 }],
                shrunkSuites: [{ suite: 'Pds2', suiteName: 'PDS 2', suiteBuildId: 9004, tests: 467, baseline: 861,
                    dropPct: 46 }] }) });
            await page.load('?pr=13575');
            report({ broken: page.el('brokenSuites').innerHTML, shrunk: page.el('shrunkSuites').innerHTML });
            """);

        assertThat(out.get("broken").asText()).contains("execution timeout — ran 1 of master&#39;s 3 tests");
        assertThat(out.get("shrunk").asText())
            .contains("<div class=\"reason\">ran <b>467</b> of master's <b>861</b> tests (<b>−46%</b>)</div>")
            .doesNotContain("master runs");
    }
}
