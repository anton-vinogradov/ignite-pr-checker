package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * PR 13692's page had eleven Rerun buttons that looked the same: the card's pair, the "Not confirmed" pair under it
 * with the same two suites, and a pair on each suite row, with nothing to say which was the next step. A suite
 * re-run from the bottom of a long list answered in the grey line at the top, past the edge of the screen. Now a
 * section's pair says how many suites it re-runs, a pair that would re-run what the pair above it re-runs is left
 * out, one button is filled as the next step, and the answer stands under the buttons that were pressed.
 */
class RerunRulesPageTest {
    private static final Path PAGE = Path.of("src/main/resources/static/index.html");

    /** The tooltip of a suite row's Rerun: what a click does, not the button's name again. */
    private static final String ROW = "Queues this suite on ci2. Its result joins the verdict when it finishes.";

    private static final String ROW_TOP = "Queues this suite on ci2, at the top of the queue. Its result joins the verdict "
        + "when it finishes.";

    /** Gives a section's pair real buttons, which the harness's elements lack. */
    private static final String PAIRS = """
        const pairs = {};
        for (const id of ['failedActs', 'brokenActs', 'blockerActs', 'oneRunActs', 'cancelledActs', 'shrunkActs', 'watchActs']) {
            const rerun = page.el(id + '-rerun'), top = page.el(id + '-top');
            rerun.dataset.top = 'false';
            top.dataset.top = 'true';
            page.el(id).querySelectorAll = () => [rerun, top];
            pairs[id] = rerun;
        }
        const primary = () => Object.entries(pairs).filter(([, b]) => b.classList.contains('primary')).map(([id]) => id)
            .concat(page.el('pendingRerun').classList.contains('primary') ? ['pendingRerun'] : []);
        const once = (name, occ, suite) => Object.assign(blocker(name, occ), { suite, suiteBuildId: suite.length,
            suiteName: suite, branchRuns: 'F', codeRuns: 1, doubts: ['ONE_RUN'] });
        """;

    @Test
    void aSectionsPairSaysHowManySuitesItReRuns() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/analyze', { body: verdict({ blockers: [blocker('A.a', 'o1'),
                Object.assign(blocker('B.b', 'o2'), { suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9003, suiteName: 'PDS' })] }) });
            await page.load('?pr=13575');
            report({ rerun: pairs.blockerActs.textContent, top: page.el('blockerActs-top').textContent,
                title: pairs.blockerActs.title });
            """);

        assertThat(out.get("rerun").asText()).isEqualTo("Rerun 2 suites");
        assertThat(out.get("top").asText()).isEqualTo("Rerun at top");
        assertThat(out.get("title").asText()).isEqualTo("Queues the 2 suites of this section on ci2. Their results join the verdict "
            + "when they finish.");
    }

    /**
     * PR 13692's buttons read "Rerun" and their tooltips "Re-run this suite": the name again. A tooltip says what a
     * click does. A merged PR keeps the verdict it had at the merge, so there it does not promise that the results
     * join the verdict.
     */
    @Test
    void aRerunsTooltipSaysWhatAClickDoes() throws Exception {
        String scenario = PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/analyze', { body: verdict({ MERGED blockers: [blocker('A.a', 'o1'),
                Object.assign(blocker('B.b', 'o2'), { suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9003, suiteName: 'PDS' })] }) });
            await page.load('?pr=13575');
            report({ section: pairs.blockerActs.title, top: page.el('blockerActs-top').title,
                rows: page.el('blockers').innerHTML });
            """;

        JsonNode open = PageScript.run("index.html", scenario.replace("MERGED", ""));
        JsonNode merged = PageScript.run("index.html",
            scenario.replace("MERGED", "mergedAt: Math.floor(page.now() / 1000) - 86400,"));

        assertThat(open.get("section").asText()).isEqualTo("Queues the 2 suites of this section on ci2. Their results "
            + "join the verdict when they finish.");
        assertThat(open.get("rows").asText()).contains("title=\"" + ROW + "\">Rerun</button>");
        assertThat(merged.get("section").asText()).isEqualTo("Queues the 2 suites of this section on ci2.");
        assertThat(merged.get("top").asText()).isEqualTo("Queues the 2 suites of this section on ci2, at the top of the "
            + "queue.");
        assertThat(merged.get("rows").asText()).contains("title=\"Queues this suite on ci2.\">Rerun</button>",
            "title=\"Queues this suite on ci2, at the top of the queue.\">Rerun at top</button>");
    }

    /** One suite ran fewer tests: the card's pair re-runs it, so its row has no pair; with two, each row has one. */
    @Test
    void aRowsPairIsLeftOutWhenThePairAboveReRunsJustThatSuite() throws Exception {
        String scenario = """
            page.route('/api/analyze', { body: verdict({ shrunkSuites: SHRUNK }) });
            await page.load('?pr=13575');
            report({ html: page.el('shrunkSuites').innerHTML });
            """;
        String one = "[{ suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9003, tests: 30, baseline: 35, dropPct: 14 }]";
        String two = "[{ suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9003, tests: 30, baseline: 35, dropPct: 14 },"
            + " { suite: 'Cache2', suiteName: 'Cache 2', suiteBuildId: 9004, tests: 30, baseline: 35, dropPct: 14 }]";

        JsonNode single = PageScript.run("index.html", PageScript.SIGNED_IN + "const SHRUNK = " + one + ";" + scenario);
        JsonNode pair = PageScript.run("index.html", PageScript.SIGNED_IN + "const SHRUNK = " + two + ";" + scenario);

        assertThat(single.get("html").asText()).doesNotContain("suite-rerun");
        assertThat(pair.get("html").asText())
            .contains("<button class=\"suite-rerun quiet\" type=\"button\" data-suite=\"Cache1\" data-top=\"false\" "
                + "title=\"" + ROW + "\">Rerun</button>")
            .contains("data-suite=\"Cache2\" data-top=\"true\" title=\"" + ROW_TOP + "\">Rerun at top</button>");
    }

    /**
     * The same rule in the lists of tests: with one blocker the card's pair re-runs its only suite, so the row has no
     * pair; with two suites each row has its quiet pair; a row of Could not be checked keeps its pair, since no pair
     * stands above it.
     */
    @Test
    void aTestListsSuiteRowHasAQuietPairUnlessThePairAboveReRunsJustItsSuite() throws Exception {
        String scenario = """
            page.route('/api/analyze', { body: verdict(VERDICT) });
            await page.load('?pr=13575');
            report({ blockers: page.el('blockers').innerHTML, unverified: page.el('unverified').innerHTML,
                sectionSuites: page.run('[...sectActs.get("blockerActs").suites]') });
            """;
        String unverified = "{ unverified: [Object.assign(blocker('C.c', 'o3'), { blocker: false,"
            + " reason: 'could not verify (TeamCity error: 502)' })] }";
        String twoSuites = "{ blockers: [blocker('A.a', 'o1'), Object.assign(blocker('B.b', 'o2'),"
            + " { suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9003, suiteName: 'PDS' })] }";
        String quietRerun = "<button class=\"suite-rerun quiet\" type=\"button\" data-suite=\"IgniteTests24Java8_Cache\" "
            + "data-top=\"false\" title=\"" + ROW + "\">Rerun</button>";

        JsonNode one = PageScript.run("index.html", PageScript.SIGNED_IN + "const VERDICT = " + unverified + ";" + scenario);
        JsonNode two = PageScript.run("index.html", PageScript.SIGNED_IN + "const VERDICT = " + twoSuites + ";" + scenario);

        assertThat(one.get("sectionSuites").toString()).isEqualTo("[\"IgniteTests24Java8_Cache\"]");
        assertThat(one.get("blockers").asText()).as("the card's pair re-runs this one suite").doesNotContain("suite-rerun");
        assertThat(one.get("unverified").asText()).as("history lookup errors recheck history instead of re-running agents")
            .doesNotContain("suite-rerun");
        assertThat(two.get("blockers").asText()).contains(quietRerun)
            .contains("data-suite=\"IgniteTests24Java8_Pds\" data-top=\"true\" title=\"" + ROW_TOP + "\">"
                + "Rerun at top</button>")
            .doesNotContain("class=\"suite-rerun\"");
    }

    @Test
    void theOneFilledButtonIsTheNextStep() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const broken = [{ suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9003, problems: ['execution timeout'],
                tests: 0, baseline: 0 }];
            page.route('/api/analyze', { body: verdict({ blockers: [once('A.a', 'o1', 'Python'), blocker('B.b', 'o2')],
                brokenSuites: broken }) });
            await page.load('?pr=13575');
            const withBroken = primary();
            page.route('/api/analyze', { body: verdict({ computedAt: page.now(), blockers: [once('A.a', 'o1', 'Python'),
                blocker('B.b', 'o2')] }) });
            await page.run('analyze')(13575);
            const notConfirmed = primary();
            page.route('/api/analyze', { body: verdict({ computedAt: page.now() + 1, blockers: [once('A.a', 'o1', 'Python'),
                once('A.b', 'o2', 'Python')] }) });
            await page.run('analyze')(13575);
            const allOnce = primary();
            page.route('/api/analyze', { body: verdict({ computedAt: page.now() + 2 }) });
            await page.run('analyze')(13575);
            const confirmed = primary();
            page.route('/api/pending', { body: { pending: true, ahead: 2, builtSha: 'ac9f829', headSha: '5ae5733',
                rewritten: false } });
            await page.run('loadPending')(page.run('lastResult'));
            const olderCode = primary();
            page.route('/api/runs', { body: [{ buildId: 9100, runAll: true, state: 'queued', name: 'RunAll', mine: true,
                webUrl: 'https://ci2.example/build/9100', startSec: 600 }] });
            await page.tick(90000);
            const runAllQueued = primary();
            page.route('/api/runs', { body: [] });
            page.route('/api/pending', { body: { pending: false, checked: true } });
            await page.run('loadPending')(page.run('lastResult'));
            page.route('/api/analyze', { body: verdict({ computedAt: page.now() + 3, brokenSuites: broken }) });
            await page.run('analyze')(13575);
            await page.tick(90000);
            const brokenAgain = primary();
            page.route('/api/reruns', { body: [{ pr: 13575, buildId: 9200, buildTypeId: 'Cache1', state: 'queued',
                webUrl: 'https://ci2.example/build/9200' }] });
            await page.tick(90000);
            const alreadyQueued = primary();
            page.route('/api/reruns', { body: [] });
            page.route('/api/settling', { body: { phase: 'settling', wave: 1, of: 2, what: '1 suite' } });
            await page.tick(90000);
            report({ withBroken, notConfirmed, allOnce, confirmed, olderCode, runAllQueued, brokenAgain, alreadyQueued,
                settling: primary() });
            """);

        assertThat(out.get("withBroken").toString()).as("broken suites first").isEqualTo("[\"brokenActs\"]");
        assertThat(out.get("notConfirmed").toString()).isEqualTo("[\"oneRunActs\"]");
        assertThat(out.get("allOnce").toString()).as("every blocker on one run: the card's pair").isEqualTo("[\"blockerActs\"]");
        assertThat(out.get("confirmed").toString()).as("confirmed blockers: nothing to re-run").isEqualTo("[]");
        assertThat(out.get("olderCode").toString()).isEqualTo("[\"pendingRerun\"]");
        assertThat(out.get("runAllQueued").toString()).as("a RunAll is queued: wait").isEqualTo("[]");
        assertThat(out.get("brokenAgain").toString()).isEqualTo("[\"brokenActs\"]");
        assertThat(out.get("alreadyQueued").toString()).as("its suite is already queued: wait").isEqualTo("[]");
        assertThat(out.get("settling").toString()).as("auto re-runs go: wait").isEqualTo("[]");
    }

    /**
     * A PR that never ran has one thing to do, and its page filled no button. Run is the next step while the PR has no
     * run to analyse and none queued or running; a queued RunAll makes the next step to wait, and a verdict hands the
     * fill to its own next step.
     */
    @Test
    void runIsTheNextStepOfAPrWithNoRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const run = () => page.el('runBtn').classList.contains('primary');
            page.route('/api/analyze', { status: 404, body: { error: 'no RunAll build for this PR', noRun: true } });
            await page.load('?pr=13575');
            const noRun = run();
            page.route('/api/runs', { body: [{ buildId: 9100, runAll: true, state: 'queued', name: 'RunAll', mine: true,
                webUrl: 'https://ci2.example/build/9100', startSec: 600 }] });
            await page.tick(90000);
            const queued = run();
            page.route('/api/runs', { body: [] });
            await page.tick(15000);
            const cancelled = run();
            page.route('/api/analyze', { body: verdict({ prNumber: 13461 }) });
            page.run('openPr')(13461, true);
            const otherPr = run();
            await page.settle();
            report({ noRun, queued, cancelled, otherPr, analysed: run() });
            """);

        assertThat(out.get("noRun").asBoolean()).isTrue();
        assertThat(out.get("queued").asBoolean()).as("a RunAll is queued: wait").isFalse();
        assertThat(out.get("cancelled").asBoolean()).as("the queued RunAll is gone").isTrue();
        assertThat(out.get("otherPr").asBoolean()).as("another PR opens with no filled button").isFalse();
        assertThat(out.get("analysed").asBoolean()).as("a PR with a verdict").isFalse();
    }

    /**
     * The checker re-runs Cache 1 in wave 1 of its auto re-runs: a manual Rerun of it would only replace that build.
     * Its row's pair is hidden while the build is queued or running, and the section's pair once the wave re-runs
     * every suite of the section. A suite someone re-runs by hand keeps its pair, and all come back when the wave ends.
     */
    @Test
    void noManualRerunStandsNextToAnAutomaticOne() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const suite = (id, name) => ({ suite: id, suiteName: name, suiteBuildId: 9003, problems: ['execution timeout'],
                tests: 0, baseline: 0 });
            // The pairs of the suite rows, which the harness's elements lack.
            const rows = ['Cache1', 'Cache2', 'IgniteTests24Java8_Cache'].map(id => {
                const b = page.el('row-' + id);
                b.dataset.suite = id;
                return b;
            });
            page.run('document').querySelectorAll = sel => sel === '.suite-rerun' ? rows : [];
            const hidden = () => ({ rows: rows.filter(b => b.classList.contains('hidden')).map(b => b.dataset.suite),
                sections: ['brokenActs', 'blockerActs'].filter(id => page.el(id).classList.contains('hidden')) });
            const rerun = (buildId, buildTypeId, state) => ({ pr: 13575, buildId, buildTypeId, state,
                webUrl: 'https://ci2.example/build/' + buildId });
            page.route('/api/analyze', { body: verdict({ brokenSuites: [suite('Cache1', 'Cache 1'), suite('Cache2', 'Cache 2')] }) });
            await page.load('?pr=13575');
            const before = hidden();
            page.route('/api/reruns', { body: [rerun(9201, 'Cache1', 'running'), rerun(9300, 'IgniteTests24Java8_Cache', 'queued')] });
            page.route('/api/settling', { body: { phase: 'settling', wave: 1, of: 2, what: '1 broken suite', rerunBuildIds: [9201] } });
            await page.tick(90000);
            const one = hidden();
            page.route('/api/reruns', { body: [rerun(9201, 'Cache1', 'running'), rerun(9202, 'Cache2', 'queued')] });
            page.route('/api/settling', { body: { phase: 'settling', wave: 1, of: 2, what: '2 broken suites',
                rerunBuildIds: [9201, 9202] } });
            await page.tick(90000);
            const both = hidden();
            page.route('/api/reruns', { body: [] });
            page.route('/api/settling', { body: { phase: 'final', wave: 0, of: 2, completedWaves: 1 } });
            await page.tick(90000);
            report({ before, one, both, after: hidden() });
            """);

        assertThat(out.get("before").toString()).isEqualTo("{\"rows\":[],\"sections\":[]}");
        assertThat(out.get("one").toString()).as("a manual re-run of Cache is no automatic one")
            .isEqualTo("{\"rows\":[\"Cache1\"],\"sections\":[]}");
        assertThat(out.get("both").toString()).isEqualTo("{\"rows\":[\"Cache1\",\"Cache2\"],\"sections\":[\"brokenActs\"]}");
        assertThat(out.get("after").toString()).isEqualTo("{\"rows\":[],\"sections\":[]}");
    }

    /**
     * When /api/pending finds that the run tested the PR's head after all, the older-code line goes. The fill moves from
     * its Run RunAll to the next step, here the pair of the blockers on one run.
     */
    @Test
    void theFillMovesOnWhenTheOlderCodeLineGoes() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/pending', { body: { pending: true, ahead: 2, builtSha: 'ac9f829', headSha: '5ae5733',
                rewritten: false } });
            page.route('/api/analyze', { body: verdict({ blockers: [once('A.a', 'o1', 'Python'), blocker('B.b', 'o2')] }) });
            await page.load('?pr=13575');
            const olderCode = primary();
            page.route('/api/pending', { body: { pending: false, checked: true } });
            await page.run('loadPending')(page.run('lastResult'));
            report({ olderCode, line: !page.el('pendingRow').classList.contains('hidden'), current: primary() });
            """);

        assertThat(out.get("olderCode").toString()).isEqualTo("[\"pendingRerun\"]");
        assertThat(out.get("line").asBoolean()).isFalse();
        assertThat(out.get("current").toString()).isEqualTo("[\"oneRunActs\"]");
    }

    /**
     * PR 13692 was merged, and its page filled Run RunAll for its older code: a RunAll of about 147 suites on ci2 that
     * would not change the verdict kept at the merge. A merged PR fills no button.
     */
    @Test
    void aMergedPrFillsNoButton() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const mergedAt = Math.floor(page.now() / 1000) - 86400;
            page.route('/api/pending', { body: { pending: true, ahead: 2, builtSha: 'ac9f829', headSha: '5ae5733',
                rewritten: false } });
            page.route('/api/analyze', { body: verdict({ mergedAt }) });
            await page.load('?pr=13575');
            const olderCode = primary();
            page.route('/api/pending', { body: { pending: false, checked: true } });
            page.route('/api/analyze', { body: verdict({ mergedAt, computedAt: page.now() + 1,
                blockers: [once('A.a', 'o1', 'Python'), blocker('B.b', 'o2')] }) });
            await page.run('analyze')(13575);
            await page.run('loadPending')(page.run('lastResult'));
            report({ olderCode, notConfirmed: primary() });
            """);

        assertThat(out.get("olderCode").toString()).isEqualTo("[]");
        assertThat(out.get("notConfirmed").toString()).isEqualTo("[]");
    }

    /**
     * A group that is the whole section has no pair of its own; one that is part of it keeps its pair, and a suite that
     * is its own group keeps its row's pair, since the section's pair re-runs more than it.
     */
    @Test
    void aGroupsPairIsLeftOutWhenItIsTheSections() throws Exception {
        String suite = "const suite = (id, name) => ({ suite: id, suiteName: name, suiteBuildId: id.length,"
            + " problems: ['non-zero exit code'], tests: 0, baseline: 0 });";
        String scenario = """
            page.route('/api/analyze', { body: verdict({ brokenSuites: SUITES, brokenGroups: GROUPS }) });
            await page.load('?pr=13575');
            report({ html: page.el('brokenSuites').innerHTML });
            """;
        String whole = "const SUITES = [suite('Pds5', 'PDS 5'), suite('Pds6', 'PDS 6')];"
            + " const GROUPS = [{ kind: 'PROBLEM', title: 'non-zero exit code', suites: SUITES, cancelled: [], rerun: ['Pds5', 'Pds6'] }];";
        String part = "const SUITES = [suite('Pds5', 'PDS 5'), suite('Pds6', 'PDS 6'), suite('Cache5', 'Cache 5')];"
            + " const GROUPS = [{ kind: 'PROBLEM', title: 'non-zero exit code', suites: SUITES.slice(0, 2), cancelled: [], rerun: ['Pds5', 'Pds6'] },"
            + " { kind: 'PROBLEM', title: 'execution timeout', suites: [SUITES[2]], cancelled: [], rerun: ['Cache5'] }];";

        JsonNode wholeOut = PageScript.run("index.html", PageScript.SIGNED_IN + suite + whole + scenario);
        JsonNode partOut = PageScript.run("index.html", PageScript.SIGNED_IN + suite + part + scenario);

        assertThat(wholeOut.get("html").asText()).doesNotContain("group-rerun")
            .contains("data-suite=\"Pds5\"", "data-suite=\"Pds6\"");
        assertThat(partOut.get("html").asText()).contains(">Rerun 2 suites</button>")
            .contains("data-suite=\"Pds5\"", "data-suite=\"Pds6\"", "data-suite=\"Cache5\"");
    }

    @Test
    void theAnswerToARerunStandsUnderItsButtonsAndTheChipAppearsAtOnce() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/rerun-suites', { status: 502, body: { error: 'Bad Gateway', nothingSent: true } }, 'POST');
            await page.load('?pr=13575');
            const note = page.el('blockerActsNote');
            await page.run('rerunSuites')(['Cache'], false, page.el('btn'), note);
            const failed = { note: note.textContent, err: note.classList.contains('err'), hidden: note.classList.contains('hidden'),
                status: page.el('status').textContent };
            page.route('/api/rerun-suites', { body: { triggered: [{ buildId: 777, btId: 'Cache',
                webUrl: 'https://ci2.example/build/777' }] } }, 'POST');
            await page.run('rerunSuites')(['Cache'], false, page.el('btn'), note);
            const queued = { note: note.textContent, hidden: note.classList.contains('hidden'),
                status: page.el('status').innerHTML, chip: page.run('lastRuns').filter(b => b.buildId === 777) };
            page.route('/api/rerun-suite', { body: { triggered: [{ buildId: 778, webUrl: 'https://ci2.example/build/778',
                belowTop: true, topRefusal: 403 }] } }, 'POST');
            await page.run('rerunSuite')('Query', true, page.el('rowBtn'));
            report({ failed, queued, row: page.run('lastRuns').filter(b => b.buildId === 778),
                rowStatus: page.el('status').textContent });
            """);

        JsonNode failed = out.get("failed");
        assertThat(failed.get("note").asText()).isEqualTo("⚠ Not queued. The service may be restarting. Try again in a moment.");
        assertThat(failed.get("err").asBoolean()).isTrue();
        assertThat(failed.get("hidden").asBoolean()).isFalse();
        assertThat(failed.get("status").asText()).isEqualTo("⚠ Not queued. The service may be restarting. Try again in a moment.");

        JsonNode queued = out.get("queued");
        assertThat(queued.get("hidden").asBoolean()).as("nothing to say under the buttons").isTrue();
        assertThat(queued.get("status").asText()).isEqualTo("Queued <a href=\"https://ci2.example/build/777\" target=\"_self\" "
            + "rel=\"noopener\" title=\"Open this build in TeamCity\">#777</a>.");
        assertThat(queued.get("chip").toString()).isEqualTo("[{\"buildId\":777,\"btId\":\"Cache\",\"state\":\"queued\","
            + "\"webUrl\":\"https://ci2.example/build/777\",\"pct\":-1}]");

        assertThat(out.get("row").get(0).get("btId").asText()).as("a row's answer names no build type").isEqualTo("Query");
        assertThat(out.get("rowStatus").asText())
            .isEqualTo("Queued #778, at the end of the queue: ci2 did not let your account move it to the top.");
    }

    @Test
    void theCardsSayWhatTheyMeanInOneLineAndNotBlamedKeepsItsPairInside() throws IOException {
        String page = Files.readString(PAGE, UTF_8).replaceAll("\\s+", " ");

        assertThat(page).contains("Tests that did not run cannot fail. Nothing to do if this PR removes tests on purpose. If not, "
                + "compare the test lists and re-run.")
            .contains("Not blockers yet: there are too few runs of this code to tell a break from a flake. <span "
                + "class=\"rerun-advice\">Re-run their suites: if they keep failing, they become blockers; if they pass, they "
                + "drop out.</span>")
            .contains("These tests failed, but TeamCity errors stopped the check. They are not counted as blockers. "
                + "The checker tries again by itself.")
            .contains("None of their failures is blamed on this PR (see Not blamed on this PR), so the results of the tests "
                + "they ran stand. Nothing to do.")
            .contains("title=\"These tests also failed on the comparison branch, are flaky, or passed in a later run.\"")
            .contains("The checker does not look for blockers in a suite that timed out or crashed: its tests may have "
                + "failed only because of that.")
            .doesNotContain("Didn't complete a reliable run", "the passes above them", "How the test classes this PR adds or "
                + "changes ran in this RunAll.</p>", "Filtered out", "mined for blockers", "hang cascade");
        assertThat(page).containsPattern("<summary>Not blamed on this PR <span id=\"filteredCount\"></span> <button class=\"help meaning-help\""
            + "[^>]*>\\?</button></summary> <p class=\"muted filtered-line\">Nothing to do for this PR. Re-run only to double-check "
            + "the flaky ones. <span class=\"sect-act hidden\" id=\"filteredActs\">");
        assertThat(page).doesNotContainPattern("<button class=\"help meaning-help\" [^>]*title=\"([^\"]+)\" aria-label=\"\\1\"");
    }

    @Test
    void brokenSuitesMatchingMasterDoNotGetAPrimaryRerun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const net = { suite: 'DotNet', suiteName: 'Platform .NET', suiteBuildId: 9003,
                problems: ['execution timeout'], problemTypes: ['TC_EXECUTION_TIMEOUT'], tests: 0, baseline: 0 };
            page.route('/api/master-suite', { body: { buildId: 8800, status: 'FAILURE',
                problemTypes: ['TC_EXECUTION_TIMEOUT'] } });
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN', brokenSuites: [net] }) });
            await page.load('?pr=13575');
            await page.settle();
            report({ primary: primary() });
            """);

        assertThat(out.path("primary").toString()).isEqualTo("[]");
    }

    @Test
    void watchVerdictHighlightsWatchSectionRerun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'WATCH',
                watch: [Object.assign(blocker('W.a', 'o1'), { blocker: false, watch: true })] }) });
            await page.load('?pr=13575');
            report({ primary: primary() });
            """);

        assertThat(out.path("primary").toString()).isEqualTo("[\"watchActs\"]");
    }

    @Test
    void cancelledRunAllHighlightsTopRunButton() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/settling', { body: { phase: 'final', reason: 'cancelled' } });
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN', interrupted: true,
                canceledSuites: 5, cancelledSuites: [{ suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9010 }] }) });
            await page.load('?pr=13575');
            report({ primary: page.el('runBtn').classList.contains('primary') });
            """);

        assertThat(out.path("primary").asBoolean()).isTrue();
    }

    @Test
    void clientWatchVerdictHighlightsTopRunButton() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/client/prs', { body: [{ number: 69, title: 'Python PR', url: 'u' }] });
            page.route('/api/client/runs', { body: [] });
            page.route('/api/client/analyze', { body: verdict({ repo: 'python', prNumber: 69, blockers: [],
                standing: 'WATCH', watch: [Object.assign(blocker('Py.t', 'o2'), { blocker: false, watch: true })] }) });
            await page.load('/python?pr=69');
            report({ primary: page.el('runBtn').classList.contains('primary') });
            """);

        assertThat(out.path("primary").asBoolean()).isTrue();
    }

    @Test
    void missingTargetBaselineDisablesRunWithExplanation() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.route('/api/prs', { body: [{ number: 13575, title: 'release', targetBranch: 'ignite-2.19' }] });
            page.route('/api/pr-baseline', { body: { baseline: 'missing', completedRuns: 0, threshold: 5,
                targetBranch: 'ignite-2.19' } });
            page.route('/api/analyze', { status: 404, body: { noRun: true } });
            await page.load('?pr=13575');
            await page.settle();
            report({
                disabled: page.el('runBtn').disabled,
                title: page.el('runBtn').title,
                primary: page.el('runBtn').classList.contains('primary')
            });
            """);

        assertThat(out.path("disabled").asBoolean()).isTrue();
        assertThat(out.path("title").asText()).contains("No completed RunAll on ignite-2.19");
        assertThat(out.path("primary").asBoolean()).isFalse();
    }

    @Test
    void questionMarkHelpTogglesInlineUnderItsHeadingWithoutWritingToTopStatus() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('?pr=13575');
            const heading = page.el('blockersTitle');
            const inserted = [];
            heading.insertAdjacentElement = (where, node) => { inserted.push({ where, text: node.textContent }); };
            const helpBtn = page.el('testMeaningBtn');
            helpBtn.title = 'Tests this PR most likely broke.';
            helpBtn.closest = sel => sel.includes('button.meaning-help') ? helpBtn : heading;
            await page.mouse('click', helpBtn, { stopPropagation() {} });
            const statusAfterHelp = page.el('status').textContent;
            const openAfterFirst = !!page.run('openMeaning');
            await page.mouse('click', helpBtn, { stopPropagation() {} });
            const openAfterSecond = !!page.run('openMeaning');
            report({ inserted, statusAfterHelp, openAfterFirst, openAfterSecond });
            """);

        assertThat(out.at("/inserted/0/where").asText()).isEqualTo("afterend");
        assertThat(out.at("/inserted/0/text").asText()).isEqualTo("Tests this PR most likely broke.");
        assertThat(out.path("statusAfterHelp").asText()).isEmpty();
        assertThat(out.path("openAfterFirst").asBoolean()).isTrue();
        assertThat(out.path("openAfterSecond").asBoolean()).isFalse();
    }

    @Test
    void actionsMenuClosesOnOutsideClick() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            await page.load('?pr=13575');
            page.el('moreRunActions').open = true;
            const outside = page.el('prTitle');
            outside.closest = () => null;
            await page.mouse('click', outside);
            report({ open: page.el('moreRunActions').open });
            """);

        assertThat(out.path("open").asBoolean()).isFalse();
    }

    @Test
    void armedNotificationMovesToHeaderAndReturnsToMenuWhenDisarmed() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + """
            page.run('window').Notification = class { close() {} };
            page.run('window').Notification.permission = 'granted';
            page.route('/api/runs', { body: [{ buildId: 9100, runAll: true, state: 'running', name: 'RunAll',
                mine: true, webUrl: 'https://ci2.example/build/9100' }] });
            await page.load('?pr=13575');
            const parentBefore = page.el('notifyBtn').parentNode?.id;
            await page.el('notifyBtn').onclick();
            const parentAfterArm = page.el('notifyBtn').parentNode?.id;
            await page.el('notifyBtn').onclick();
            const parentAfterDisarm = page.el('notifyBtn').parentNode?.id;
            report({ parentBefore, parentAfterArm, parentAfterDisarm });
            """);

        assertThat(out.path("parentBefore").asText()).isEqualTo("moreRunActionsItems");
        assertThat(out.path("parentAfterArm").asText()).isEqualTo("actions");
        assertThat(out.path("parentAfterDisarm").asText()).isEqualTo("moreRunActionsItems");
    }

    @Test
    void headerFailedPairQueuesOnlyEligibleFailedSuites() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            page.route('/api/analyze', { body: verdict({
                blockers: [blocker('A.a', 'o1')],
                watch: [Object.assign(blocker('W.w', 'o2'), { suite: 'WatchSuite', suiteName: 'Watch', blocker: false, watch: true })],
                filtered: [Object.assign(blocker('F.f', 'o3'), { suite: 'FilteredSuite', blocker: false })],
                unverified: [Object.assign(blocker('U.u', 'o4'), { suite: 'UnverifiedSuite', blocker: false })],
                brokenSuites: [
                    { suite: 'TimeoutSuite', suiteName: 'Timeout', suiteBuildId: 9003, problems: ['execution timeout'], tests: 0, baseline: 0 },
                    { suite: 'CompileSuite', suiteName: 'Compile', suiteBuildId: 9004, problems: ['compilation error'], compileError: true, tests: 0, baseline: 0 }
                ],
                shrunkSuites: [{ suite: 'ShrunkSuite', suiteName: 'Shrunk', suiteBuildId: 9005, tests: 30, baseline: 50, dropPct: 40 }],
                interrupted: true,
                canceledSuites: 2,
                cancelledSuites: [
                    { suite: 'TcCancelled', suiteName: 'TC Cancelled', suiteBuildId: 9006, byTeamCity: true },
                    { suite: 'UserCancelled', suiteName: 'User Cancelled', suiteBuildId: 9007, cancelledBy: 'bob', byTeamCity: false }
                ]
            }) });
            await page.load('?pr=13575');
            const label = pairs.failedActs.textContent;
            const title = pairs.failedActs.title;
            const suites = [...page.run('sectActs.get("failedActs").suites')];
            const visible = !page.el('failedActs').classList.contains('hidden');
            page.route('/api/runs', { body: [{ buildId: 9100, runAll: true, state: 'running', name: 'RunAll' }] });
            await page.tick(90000);
            const hiddenWhileRunAllRuns = page.el('failedActs').classList.contains('hidden');
            report({ label, title, suites, visible, hiddenWhileRunAllRuns });
            """);

        assertThat(out.get("visible").asBoolean()).isTrue();
        assertThat(out.get("label").asText()).isEqualTo("Rerun 4 suites");
        assertThat(out.get("title").asText()).isEqualTo("Queues the 4 failed suites on ci2. Their results join the verdict when they finish.");
        assertThat(out.get("suites").toString())
            .isEqualTo("[\"IgniteTests24Java8_Cache\",\"WatchSuite\",\"TimeoutSuite\",\"TcCancelled\"]");
        assertThat(out.get("hiddenWhileRunAllRuns").asBoolean()).isTrue();
    }

    @Test
    void leafCompileFailureGainsRerunOnlyWhenHeadMovesPastItsTestedCommit() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + PAIRS + """
            const BASE = 'a'.repeat(40);
            const HEAD = 'b'.repeat(40);
            const compile = { suite: 'CompileSuite', suiteName: 'Compile', suiteBuildId: 9004,
                problems: ['compilation error'], compileError: true, tests: 0, baseline: 0 };
            const buildRoot = { suite: 'Build', suiteName: 'Build', suiteBuildId: 9001,
                problems: ['compilation error'], compileError: true, tests: 0, baseline: 0 };
            const victim = { suite: 'Cache1', suiteName: 'Cache 1', suiteBuildId: 9002,
                problems: ['failed dependency'], failedUpstream: { suite: 'Build', buildId: 9001, name: 'Build' }, tests: 0, baseline: 0 };
            const groups = [
                { kind: 'UPSTREAM', title: 'Build failed — 1 suite that needs it did not run; fix the build, then /run-all',
                    root: buildRoot, upstream: { suite: 'Build', buildId: 9001, name: 'Build' }, suites: [victim], cancelled: [], rerun: [] },
                { kind: 'PROBLEM', title: 'compilation error', root: null, upstream: null, suites: [compile], cancelled: [], rerun: [] }
            ];
            page.route('/api/pending', { body: { pending: false, checked: true } });
            page.route('/api/analyze', { body: verdict({ blockers: [], standing: 'UNPROVEN', revision: BASE,
                brokenSuites: [buildRoot, victim, compile], brokenGroups: groups }) });
            await page.load('?pr=13575');
            const sameCommit = {
                broken: [...page.run('sectActs.get("brokenActs").suites')],
                failed: [...page.run('sectActs.get("failedActs").suites')],
                advice: page.el('brokenAdvice').textContent,
                html: page.el('brokenSuites').innerHTML
            };
            page.route('/api/pending', { body: { pending: true, ahead: 1, builtSha: BASE.slice(0, 7),
                headSha: HEAD.slice(0, 7), builtRevision: BASE, headRevision: HEAD, rewritten: false } });
            await page.run('loadPending')(page.run('lastResult'));
            const newerHead = {
                broken: [...page.run('sectActs.get("brokenActs").suites')],
                failed: [...page.run('sectActs.get("failedActs").suites')],
                advice: page.el('brokenAdvice').textContent
            };
            page.run('renderResult')(verdict({ blockers: [], standing: 'UNPROVEN', revision: BASE,
                brokenSuites: [buildRoot, victim, compile], brokenGroups: groups,
                otherCodeRuns: [{ suite: 'CompileSuite', suiteName: 'Compile', buildId: 9010, revision: HEAD }] }), { quiet: true });
            const failedAgainOnNewerHead = {
                broken: [...page.run('sectActs.get("brokenActs").suites')],
                failed: [...page.run('sectActs.get("failedActs").suites')]
            };
            report({ sameCommit, newerHead, failedAgainOnNewerHead });
            """);

        assertThat(out.at("/sameCommit/broken").toString()).isEqualTo("[]");
        assertThat(out.at("/sameCommit/failed").toString()).isEqualTo("[]");
        assertThat(out.at("/sameCommit/advice").asText()).contains("A suite that failed to compile has no “Rerun”");
        assertThat(out.at("/sameCommit/html").asText()).doesNotContain("suite-rerun");

        assertThat(out.at("/newerHead/broken").toString()).isEqualTo("[\"CompileSuite\"]");
        assertThat(out.at("/newerHead/failed").toString()).isEqualTo("[\"CompileSuite\"]");

        assertThat(out.at("/failedAgainOnNewerHead/broken").toString()).isEqualTo("[]");
        assertThat(out.at("/failedAgainOnNewerHead/failed").toString()).isEqualTo("[]");
    }
}
