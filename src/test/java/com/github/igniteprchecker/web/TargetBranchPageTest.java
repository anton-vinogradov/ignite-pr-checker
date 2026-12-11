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
    void aLaunchRefusalSupersedesAnOlderReadyReadAndNamesTheTargetItChecked() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const ready = {baseline:'ready', completedRuns:5, threshold:5, targetBranch:'master'};
            page.route('/api/prs', { body:[{number:13575, title:'release', targetBranch:'master'}] });
            page.route('/api/analyze', { status:404, body:{noRun:true} });
            page.route('/api/pr-baseline', { body:ready });
            await page.load('?pr=13575');
            let finishOldRead;
            page.route('/api/pr-baseline', () => new Promise(resolve => finishOldRead = () => resolve({body:ready})));
            const oldRead = page.run('updateBaseline')(true);
            page.route('/api/trigger', { status:409, body:{baseline:'missing', targetBranch:'ignite-2.19',
                buildUrl:'https://ci2.example/config'} }, 'POST');
            await page.run('doTrigger')('trigger', false, page.el('runBtn'));
            finishOldRead();
            await oldRead;
            page.run('renderPrList')();
            report({ shown:!page.el('baselineNotice').classList.contains('hidden'), title:page.text('baselineTitle'),
                head:page.text('prTitle'), next:page.text('prCheckNext'), primary:page.el('runBtn').classList.contains('primary') });
            """);
        assertThat(out.get("shown").asBoolean()).isTrue();
        assertThat(out.get("title").asText()).isEqualTo("No completed RunAll on ignite-2.19");
        assertThat(out.get("head").asText()).contains("ignite-2.19").doesNotContain("master");
        assertThat(out.get("next").asText()).isEmpty();
        assertThat(out.get("primary").asBoolean()).isFalse();
    }

    @Test
    void aQueuedRunClearsTheOldMissingWarningUntilTheCountCanBeReadAgain() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const branch = 'ignite-2.19';
            page.route('/api/prs', { body:[{number:13575, title:'release', targetBranch:branch}] });
            page.route('/api/pr-baseline', { body:{baseline:'missing', completedRuns:0, threshold:5, targetBranch:branch} });
            page.route('/api/analyze', { status:404, body:{noRun:true} });
            await page.load('?pr=13575');
            page.route('/api/trigger', { body:{triggered:[{buildId:123, webUrl:'https://ci2.example/build/123'}]} }, 'POST');
            await page.run('doTrigger')('trigger', false, page.el('runBtn'));
            await page.settle();
            const wasHidden = page.el('baselineNotice').classList.contains('hidden');
            const suggestedRun = page.el('runBtn').classList.contains('primary');
            const reads = page.fetches('/api/pr-baseline').length;
            page.route('/api/pr-baseline', { body:{baseline:'ready', completedRuns:2, threshold:5, targetBranch:branch} });
            await page.tick(90000);
            await page.run('updateBaseline')();
            report({ wasHidden, suggestedRun, reads, details:page.text('baselineDetail'),
                hidden:page.el('baselineNotice').classList.contains('hidden') });
            """);
        assertThat(out.get("wasHidden").asBoolean()).isTrue();
        assertThat(out.get("suggestedRun").asBoolean()).isFalse();
        assertThat(out.get("reads").asInt()).isEqualTo(1);
        assertThat(out.get("hidden").asBoolean()).isFalse();
        assertThat(out.get("details").asText()).contains("2 of 5");
    }

    @Test
    void aLaunchReplyForThePreviousTargetLeavesTheCurrentBranchAlone() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/prs', { body:[{number:13575, title:'release', targetBranch:'master'}] });
            page.route('/api/pr-baseline', { body:{baseline:'ready', completedRuns:5, threshold:5, targetBranch:'master'} });
            await page.load('?pr=13575');
            let finishLaunch;
            page.route('/api/trigger', () => new Promise(resolve => finishLaunch = () => resolve({
                status:409, body:{baseline:'missing', targetBranch:'master'}
            })), 'POST');
            const launch = page.run('doTrigger')('trigger', false, page.el('runBtn'));
            await page.settle();
            page.route('/api/pr-baseline', { body:{baseline:'ready', completedRuns:2, threshold:5, targetBranch:'ignite-2.19'} });
            page.run('setPrTitle')(13575, 'release', null, null, 'ignite-2.19');
            await page.settle();
            finishLaunch();
            await launch;
            report({title:page.text('baselineTitle'), details:page.text('baselineDetail'), head:page.text('prTitle')});
            """);
        assertThat(out.get("head").asText()).contains("ignite-2.19").doesNotContain("master");
        assertThat(out.get("title").asText()).contains("Limited RunAll history", "ignite-2.19");
        assertThat(out.get("details").asText()).contains("2 of 5");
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
                ...(legacy ? { targetBranch: undefined } : { targetBranch: 'master' }), blockers: [], tcBase: 'https://ci2.example/' }) });
            await page.load('/ignite?pr=13575&build=9001');
            report({ verdict: page.el('publicVerdict').innerHTML });
            """);

        assertThat(out.get("verdict").asText()).contains("Target branch: ignite-2.19", "Compared with master",
            "The PR now targets ignite-2.19.", "No blockers found in this run").doesNotContain("✓ No blockers");
    }

    @Test
    void masterTargetBranchKeepsMasterLabelsAndNewTestTag() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            const b = Object.assign(blocker('NewTest.testCreate', 'occ-1'), { doubts: ['NO_MASTER_HISTORY'] });
            const node = { suite: 'Node', suiteBuildId: 9010, suiteName: 'Node', problems: ['execution timeout'],
                tests: 10, baseline: 20, problemTypes: ['TC_EXECUTION_TIMEOUT'] };
            page.route('/api/analyze', { body: verdict({ targetBranch: 'master', blockers: [b],
                brokenSuites: [node],
                brokenGroups: [{ kind: 'PROBLEM', title: 'execution timeout', suites: [node], cancelled: [], rerun: ['Node'] }],
                shrunkSuites: [{ suite: 'Cache', suiteBuildId: 9011, suiteName: 'Cache', tests: 8, baseline: 20,
                    dropPct: 60 }] }) });
            let finishMaster;
            page.route('/api/master-suite', () => new Promise(done => { finishMaster = done; }));
            await page.load('?pr=13575');
            const checking = page.text('brokenSuites');
            finishMaster({ body: { buildId: 0 } });
            await page.settle();
            report({ blockers: page.el('blockers').innerHTML, shrunkHead: page.text('shrunkHead'),
                shrunk: page.text('shrunkSuites'), checking, after: page.text('master-suite-Node') });
            """);

        assertThat(out.get("blockers").asText()).contains("new test / no master history")
            .doesNotContain("no history on master");
        assertThat(out.get("shrunkHead").asText()).isEqualTo("Fewer tests than master");
        assertThat(out.get("shrunk").asText()).contains("ran 8 of master's 20 tests (−60%)");
        assertThat(out.get("checking").asText()).contains("Master: checking…").doesNotContain("master: checking…");
        assertThat(out.get("after").asText()).isEqualTo("Master: no completed run found");
    }
}
