package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class TargetBranchPageTest {
    @Test
    void releasePrNamesItsTargetBeforeItsFirstRunAndLinksToTheMissingBaseline() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const branch = 'release/<candidate>';
            const pr = { number: 13575, title: 'Release version', targetBranch: branch };
            page.route('/api/prs', { body: [pr] });
            page.route('/api/pr-title', { body: pr });
            page.route('/api/analyze', { status: 404, body: {} });
            const link = 'https://ci2.example/buildConfiguration/RunAll?branch=release%2F%3Ccandidate%3E';
            page.route('/api/trigger', { status: 409, body: { baseline: 'missing', targetBranch: branch, buildUrl: link } }, 'POST');
            await page.load('?pr=13575');
            await page.run('doTrigger')('trigger', 'false', page.el('run'));
            report({ list: page.el('prList').innerHTML, head: page.el('prTitle').innerHTML, refusal: page.el('status').innerHTML,
                force: page.el('statusForce').classList.contains('hidden') });
            """);

        assertThat(out.get("list").asText()).contains("release/&lt;candidate&gt;").doesNotContain("<candidate>");
        assertThat(out.get("head").asText()).contains("release/&lt;candidate&gt;").doesNotContain("<candidate>");
        assertThat(out.get("refusal").asText()).contains("No completed RunAll", "release/&lt;candidate&gt;",
            "href=\"https://ci2.example/buildConfiguration/RunAll?branch=release%2F%3Ccandidate%3E\"");
        assertThat(out.get("force").asBoolean()).isTrue();
    }

    @Test
    void openingAPrExplainsWhetherItsTargetIsReadyBeforeAnyonePressesRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const target = 'ignite-2.19';
            page.route('/api/prs', { body: [{number:13575, title:'release', targetBranch:target}] });
            page.route('/api/analyze', { status:404, body:{noRun:true} });
            const answer = (baseline, completedRuns) => page.route('/api/pr-baseline', { body: {
                targetBranch:target, threshold:5, baseline, completedRuns,
                buildUrl:baseline === 'missing' ? 'https://ci2.example/config' : undefined } });
            const read = () => ({ hidden:page.el('baselineNotice').classList.contains('hidden'),
                title:page.text('baselineTitle'), details:page.text('baselineDetail'), url:page.el('baselineLink').href });
            answer('missing', 0);
            await page.load('?pr=13575');
            const missing = read();
            answer('running', 0);
            await page.run('updateBaseline')(true);
            const running = read();
            answer('ready', 1);
            await page.run('updateBaseline')(true);
            const thin = read();
            answer('ready', 5);
            await page.run('updateBaseline')(true);
            const ready = read();
            page.route('/api/pr-baseline', {status:503,body:{}});
            await page.run('updateBaseline')(true);
            report({missing,running,thin,ready,unknown:read()});
            """);
        assertThat(out.at("/missing/title").asText()).contains("No completed RunAll", "ignite-2.19");
        assertThat(out.at("/missing/hidden").asBoolean()).isFalse();
        assertThat(out.at("/missing/url").asText()).isEqualTo("https://ci2.example/config");
        assertThat(out.at("/running/title").asText()).contains("Waiting for the first RunAll");
        assertThat(out.at("/thin/details").asText()).contains("1 of 5", "existing failure");
        assertThat(out.at("/ready/hidden").asBoolean()).isTrue();
        assertThat(out.at("/unknown/title").asText()).contains("history is unavailable");
    }

    @Test
    void aMasterPrWithFiveRunsKeepsItsVerdictAndHasNoHistoryWarning() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/prs', { body:[{number:13575, title:'Regular PR', targetBranch:'master'}] });
            page.route('/api/pr-baseline', { body:{baseline:'ready', completedRuns:5, threshold:5, targetBranch:'master'} });
            await page.load('?pr=13575');
            report({ hidden:page.el('baselineNotice').classList.contains('hidden'), head:page.text('prTitle'),
                final:page.el('prCheckStatus').dataset.state, verdict:page.text('verdictText') });
            """);
        assertThat(out.get("hidden").asBoolean()).isTrue();
        assertThat(out.get("head").asText()).contains("master");
        assertThat(out.get("final").asText()).isEqualTo("final");
        assertThat(out.get("verdict").asText()).containsIgnoringCase("blocker");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicVerdictKeepsTheOriginalComparisonWhenThePrChangesTargetOnTheSameCommit(boolean legacy) throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + "const legacy = " + legacy + ";\n" + """
            const sha = 'a'.repeat(40);
            page.route('/api/me', { status: 401, body: {} });
            page.route('/api/prs', { body: [{ number: 13575, title: 'Release version', headSha: sha, targetBranch: 'ignite-2.19' }] });
            page.route('/api/public/verdict', { body: verdict({ project: 'ignite', pr: 13575, revision: sha, standing: 'CLEAN',
                ...(legacy ? {} : { targetBranch: 'master' }), blockers: [], tcBase: 'https://ci2.example/' }) });
            await page.load('/ignite?pr=13575&build=9001');
            report({ verdict: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("verdict").asText()).contains("Target branch: ignite-2.19", "Compared with master",
            "The PR now targets ignite-2.19.", "No blockers found in this run").doesNotContain("✓ No blockers");
    }
}
