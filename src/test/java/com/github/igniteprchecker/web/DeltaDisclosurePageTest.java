package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Verifies touch and keyboard disclosure of the full RunAll-to-RunAll blocker comparison without the 12-item tooltip
 * cap, including cross-suite persistence notes and current-report details.
 */
class DeltaDisclosurePageTest {
    private static final String CONTROLS = """
        let deltaControls = 0;
        function deltaControl(kind) {
            const el = page.el('deltaControl' + deltaControls++);
            el.dataset.deltaToggle = kind;
            el.closest = sel => sel === 'button[data-delta-toggle]' ? el : null;
            return el;
        }
        """;

    private static String russian() throws IOException {
        return PageScript.SIGNED_IN + "const CATALOG = "
            + Files.readString(Path.of("src/main/resources/static/ru.json"), UTF_8) + ";\n" + """
            page.route('/ru.json', { body: CATALOG });
            page.route('/api/me', { body: { username: 'alice', admin: false, jiraInCookie: false, lang: 'ru' } });
            """;
    }

    @Test
    void tapOpensAllThirteenChangedBlockersWithoutTooltipTruncation() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const appeared = Array.from({ length: 13 }, (_, i) => ({
                name: `org.apache.ignite.NewBlocker${i + 1}Test.testCase${i + 1}`,
                suite: 'IgniteTests24Java8_Cache',
                suiteName: 'Cache'
            }));
            const fixed = Array.from({ length: 13 }, (_, i) => ({
                name: `org.apache.ignite.DroppedBlocker${i + 1}Test.testFixed${i + 1}`,
                suite: 'IgniteTests24Java8_Pds',
                suiteName: 'PDS'
            }));
            const currentBlockers = appeared.map((t, i) => ({
                testId: String(1000 + i),
                name: t.name,
                suite: t.suite,
                suiteBuildId: 9102,
                suiteName: 'Cache 1',
                occurrenceId: 'occ-' + (i + 1),
                blocker: true,
                watch: false,
                reason: i === 12 ? 'not seen failing in 100 master runs; failed the only run on this branch' : null,
                branchRuns: i === 12 ? 'F' : 'FFF',
                codeRuns: i === 12 ? 1 : 3,
                doubts: i === 12 ? ['ONE_RUN'] : []
            }));
            page.route('/api/analyze', { body: verdict({ blockers: currentBlockers }) });
            page.route('/api/delta', { body: {
                delta: { prevBuildId: 9000, latestBuildId: 9001, appeared, fixed, persisting: 4 },
                history: []
            } });
            await page.load('?pr=13575');
            const before = {
                summary: page.el('delta').textContent,
                panelHidden: page.el('deltaPanel').classList.contains('hidden'),
                deltaHtml: page.el('delta').innerHTML
            };
            const newBtn = deltaControl('new');
            await page.mouse('click', newBtn);
            const opened = {
                panelHidden: page.el('deltaPanel').classList.contains('hidden'),
                panelHtml: page.el('deltaPanel').innerHTML,
                panelText: page.el('deltaPanel').textContent,
                expandedAttr: newBtn.getAttribute('aria-expanded'),
                deltaHtml: page.el('delta').innerHTML
            };
            await page.mouse('click', newBtn);
            const closed = {
                panelHidden: page.el('deltaPanel').classList.contains('hidden'),
                panelHtml: page.el('deltaPanel').innerHTML,
                expandedAttr: newBtn.getAttribute('aria-expanded'),
                deltaHtml: page.el('delta').innerHTML
            };
            report({ before, opened, closed });
            """);

        assertThat(out.get("before").get("summary").asText())
            .isEqualTo("Blockers since the previous RunAll: 13 new · 13 dropped out · 4 still blocking");
        assertThat(out.get("before").get("panelHidden").asBoolean()).isTrue();
        assertThat(out.get("before").get("deltaHtml").asText()).contains("aria-expanded=\"false\"");

        JsonNode opened = out.get("opened");
        assertThat(opened.get("panelHidden").asBoolean()).isFalse();
        assertThat(opened.get("expandedAttr").asText()).isEqualTo("true");
        assertThat(opened.get("deltaHtml").asText()).contains("aria-expanded=\"true\"", "title=\"Hide the changed blockers\"");
        String panelText = opened.get("panelText").asText();
        assertThat(panelText).contains("New blockers (13)", "Stopped blocking (13)",
            "No longer blockers: passed, moved to another list, or did not run.");
        for (int i = 1; i <= 13; i++) {
            assertThat(panelText)
                .contains("NewBlocker" + i + "Test.testCase" + i)
                .contains("DroppedBlocker" + i + "Test.testFixed" + i);
        }
        assertThat(opened.get("panelHtml").asText())
            .contains("Cache 1")
            .contains("1 run")
            .contains("not seen failing in 100 master runs; failed the only run on this branch")
            .contains("buildConfiguration/IgniteTests24Java8_Cache/9102?buildTab=tests");

        JsonNode closed = out.get("closed");
        assertThat(closed.get("panelHidden").asBoolean()).isTrue();
        assertThat(closed.get("panelHtml").asText()).isEmpty();
        assertThat(closed.get("expandedAttr").asText()).isEqualTo("false");
        assertThat(closed.get("deltaHtml").asText()).contains("aria-expanded=\"false\"");
    }

    @Test
    void keyboardEnterSpaceAndEscapeControlTheChangedBlockersPanel() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: 'org.apache.ignite.A.a', suite: 'Cache', suiteName: 'Cache' }],
                    fixed: [{ name: 'org.apache.ignite.B.b', suite: 'PDS', suiteName: 'PDS' }],
                    persisting: 1
                },
                history: []
            } });
            await page.load('?pr=13575');
            const newBtn = deltaControl('new');
            const fixedBtn = deltaControl('fixed');
            let enterPrevented = false;
            await page.keydown('Enter', newBtn, { preventDefault() { enterPrevented = true; } });
            const afterEnter = {
                open: !page.el('deltaPanel').classList.contains('hidden'),
                expanded: newBtn.getAttribute('aria-expanded'),
                focused: page.run('document').activeElement === newBtn
            };
            let spacePrevented = false;
            await page.keydown(' ', fixedBtn, { preventDefault() { spacePrevented = true; } });
            const afterSpaceCloseOnOtherBtn = {
                open: !page.el('deltaPanel').classList.contains('hidden'),
                expanded: fixedBtn.getAttribute('aria-expanded'),
                focused: page.run('document').activeElement === fixedBtn
            };
            await page.keydown(' ', fixedBtn);
            const reopenedBySpace = !page.el('deltaPanel').classList.contains('hidden');
            await page.keydown('Escape', fixedBtn);
            const afterEscape = {
                open: !page.el('deltaPanel').classList.contains('hidden'),
                deltaHtml: page.el('delta').innerHTML
            };
            report({ enterPrevented, spacePrevented, afterEnter, afterSpaceCloseOnOtherBtn, reopenedBySpace,
                afterEscape });
            """);

        assertThat(out.get("enterPrevented").asBoolean()).isTrue();
        assertThat(out.get("spacePrevented").asBoolean()).isTrue();
        assertThat(out.get("afterEnter").get("open").asBoolean()).isTrue();
        assertThat(out.get("afterEnter").get("expanded").asText()).isEqualTo("true");
        assertThat(out.get("afterEnter").get("focused").asBoolean()).isTrue();

        assertThat(out.get("afterSpaceCloseOnOtherBtn").get("open").asBoolean()).isFalse();
        assertThat(out.get("afterSpaceCloseOnOtherBtn").get("expanded").asText()).isEqualTo("false");
        assertThat(out.get("afterSpaceCloseOnOtherBtn").get("focused").asBoolean()).isTrue();

        assertThat(out.get("reopenedBySpace").asBoolean()).isTrue();
        assertThat(out.get("afterEscape").get("open").asBoolean()).isFalse();
        assertThat(out.get("afterEscape").get("deltaHtml").asText()).contains("aria-expanded=\"false\"");
    }

    @Test
    void aTestDroppedOutOnClangWhileBlockingOnLinuxShowsBothSuitesAndCurrentReportDetails() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const clangName = 'IgniteThinClientTest: IgniteClientTestSuite.IgniteClientReconnect[/opt/teamcity/work/425d7af4e9aa99d9/cfg]';
            const linuxName = 'IgniteThinClientTest: IgniteClientTestSuite.IgniteClientReconnect[/opt/teamcity/work/9988776655443322/cfg]';
            page.route('/api/analyze', { body: verdict({
                blockers: [{
                    testId: '5272433775095107011',
                    name: linuxName,
                    suite: 'IgniteTests24Java8_PlatformCPPCMakeLinux',
                    suiteBuildId: 9105,
                    suiteName: 'Platform C++ CMake (Linux)',
                    occurrenceId: 'occ-linux',
                    blocker: true,
                    watch: false,
                    reason: 'not seen failing in 100 master runs; failed all 3 runs on this branch',
                    branchRuns: 'FFF',
                    codeRuns: 3,
                    doubts: []
                }]
            }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [],
                    fixed: [{
                        name: clangName,
                        suite: 'IgniteTests24Java8_PlatformCPPCMakeLinuxClang',
                        suiteName: 'Platform C++ CMake (Linux Clang)'
                    }],
                    persisting: 1
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('fixed'));
            report({
                summary: page.el('delta').textContent,
                panelText: page.el('deltaPanel').textContent,
                panelHtml: page.el('deltaPanel').innerHTML
            });
            """);

        assertThat(out.get("summary").asText())
            .isEqualTo("Blockers since the previous RunAll: no new · 1 dropped out · 1 still blocking");
        assertThat(out.get("panelText").asText())
            .contains("Stopped blocking (1)")
            .contains("IgniteClientTestSuite.IgniteClientReconnect[cfg]")
            .contains("Platform C++ CMake (Linux Clang)")
            .contains("Still blocking in Platform C++ CMake (Linux)")
            .contains("not seen failing in 100 master runs; failed all 3 runs on this branch");
        assertThat(out.get("panelHtml").asText())
            .contains("buildConfiguration/IgniteTests24Java8_PlatformCPPCMakeLinux/9105?buildTab=tests");
    }

    @Test
    void droppedOutTestsMovedToOtherListsOrUnrunSuitesShowCurrentReportState() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const item = (name, suite, suiteName) => ({ name: 'org.apache.ignite.' + name, suite, suiteName });
            page.route('/api/analyze', { body: verdict({
                blockers: [],
                watch: [Object.assign(blocker('WatchTest.testFlap', 'occ-w'), {
                    suite: 'SuiteWatch', suiteName: 'Watch Suite', blocker: false, watch: true,
                    reason: 'failed the only run on commit 3fdf446; the 2 earlier runs were on other code'
                })],
                filtered: [Object.assign(blocker('FilteredTest.testMaster', 'occ-f'), {
                    suite: 'SuiteFiltered', suiteName: 'Filtered Suite', blocker: false, watch: false,
                    reason: 'not failing in the last finished run (passed on re-run)'
                })],
                unverified: [Object.assign(blocker('UnverifiedTest.testErr', 'occ-u'), {
                    suite: 'SuiteUnv', suiteName: 'Unverified Suite', blocker: false, watch: false,
                    reason: 'could not verify (TeamCity error: 502 Bad Gateway)'
                })],
                cancelledSuites: [{ suite: 'SuiteCancelled', suiteBuildId: 9110, suiteName: 'Cancelled Suite',
                    tests: 17, cancelledBy: 'alice' }],
                canceledSuites: 1,
                interrupted: true,
                brokenSuites: [{ suite: 'SuiteBroken', suiteBuildId: 9111, suiteName: 'Broken Suite',
                    problems: ['execution timeout'] }]
            }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [],
                    fixed: [
                        item('WatchTest.testFlap', 'SuiteWatch', 'Watch Suite'),
                        item('FilteredTest.testMaster', 'SuiteFiltered', 'Filtered Suite'),
                        item('UnverifiedTest.testErr', 'SuiteUnv', 'Unverified Suite'),
                        item('CancelledTest.testSkip', 'SuiteCancelled', 'Cancelled Suite'),
                        item('BrokenTest.testHang', 'SuiteBroken', 'Broken Suite'),
                        item('CleanTest.testOk', 'SuiteClean', 'Clean Suite')
                    ],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('fixed'));
            report({ panelText: page.el('deltaPanel').textContent });
            """);

        assertThat(out.get("panelText").asText())
            .contains("In “Recently started failing” — failed the only run on commit 3fdf446; the 2 earlier runs were on other code")
            .contains("In “Not blamed on this PR” — not failing in the last finished run (passed on re-run)")
            .contains("In “Could not be checked” — could not verify (TeamCity error: 502 Bad Gateway)")
            .contains("Suite did not finish in this RunAll")
            .doesNotContain("Suite never ran in this RunAll")
            .contains("Suite broke in this RunAll")
            .contains("CleanTest.testOkClean Suite");
    }

    @Test
    void theDisclosedPanelSpeaksRussianWithoutSplitUnitsOrUntranslatedEnglish() throws Exception {
        JsonNode out = PageScript.run("index.html", russian() + CONTROLS + """
            const cppTest = 'IgniteThinClientTest: IgniteClientTestSuite.IgniteClientReconnect';
            page.route('/api/analyze', { body: verdict({
                blockers: [
                    Object.assign(blocker('CacheNewTest.testNew', 'occ-1'), {
                        suite: 'IgniteTests24Java8_Cache', suiteName: 'Cache',
                        reason: 'not seen failing in 100 master runs; failed the only run on this branch',
                        branchRuns: 'F', codeRuns: 1, doubts: ['ONE_RUN']
                    }),
                    {
                        testId: '5272433775095107012',
                        name: cppTest,
                        suite: 'IgniteTests24Java8_PlatformCPPCMakeLinux',
                        suiteBuildId: 9105,
                        suiteName: 'Platform C++',
                        occurrenceId: 'occ-2',
                        blocker: true,
                        watch: false,
                        reason: 'not seen failing in 100 master runs; failed all 3 runs on this branch',
                        branchRuns: 'FFF',
                        codeRuns: 3,
                        doubts: []
                    }
                ],
                cancelledSuites: [{ suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9110, suiteName: 'PDS' }],
                canceledSuites: 1,
                interrupted: true
            }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: 'org.apache.ignite.CacheNewTest.testNew', suite: 'IgniteTests24Java8_Cache', suiteName: 'Cache' }],
                    fixed: [
                        { name: cppTest, suite: 'IgniteTests24Java8_PlatformCPPCMakeLinuxClang', suiteName: 'Platform C++' },
                        { name: 'org.apache.ignite.PdsOldTest.testOld', suite: 'IgniteTests24Java8_Pds', suiteName: 'PDS' }
                    ],
                    persisting: 1
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('new'));
            report({
                texts: { delta: page.el('delta').textContent, deltaPanel: page.el('deltaPanel').textContent },
                html: page.el('delta').innerHTML + '\\n' + page.el('deltaPanel').innerHTML
            });
            """);

        String panelText = out.get("texts").get("deltaPanel").asText();
        assertThat(panelText)
            .contains("Новые блокеры (1)")
            .contains("Перестали блокировать (2)")
            .contains("Больше не блокеры: прошли, перешли в другой список или не запускались.")
            .contains("По-прежнему блокирует в Platform C++")
            .contains("Сьюта не завершилась в этом RunAll");
        assertThat(EnglishLeft.in(out.get("texts"), out.get("html").asText(),
            List.of("Cache", "PDS", "Platform C++"), Pattern.compile("(?!)"))).isEmpty();
        assertThat(SplitUnits.in(out.get("html").asText())).isEmpty();
    }

    @Test
    void ciNamesAndReasonsInTheDisclosedPanelAreHtmlEscaped() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const q = '" onmouseover="alert(1)" <script>';
            page.route('/api/analyze', { body: verdict({
                blockers: [{
                    testId: '999',
                    name: 'org.apache.ignite.EvilTest.testXss' + q,
                    suite: 'Suite' + q,
                    suiteBuildId: 9105,
                    suiteName: 'SuiteName' + q,
                    occurrenceId: 'occ' + q,
                    blocker: true,
                    watch: false,
                    reason: 'failed' + q,
                    branchRuns: 'F',
                    codeRuns: 1,
                    doubts: []
                }]
            }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: 'org.apache.ignite.EvilTest.testXss' + q, suite: 'Suite' + q, suiteName: 'SuiteName' + q }],
                    fixed: [{ name: 'org.apache.ignite.EvilTest.testXss' + q, suite: 'Other' + q, suiteName: 'OtherName' + q }],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('new'));
            report({ html: page.el('delta').innerHTML + '\\n' + page.el('deltaPanel').innerHTML });
            """);

        assertThat(out.get("html").asText())
            .contains("&quot; onmouseover=&quot;alert(1)&quot; &lt;script&gt;")
            .doesNotContain("\" onmouseover=\"alert(1)\"")
            .doesNotContain("<script>");
    }

    @Test
    void sameRunRefreshKeepsFocusedTcLinkAndAvoidsUnchangedDomRewrite() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const b1 = Object.assign(blocker('AlphaTest.testOne', 'occ-1'), {
                testId: '1001', suite: 'IgniteTests24Java8_Cache', suiteBuildId: 9102, suiteName: 'Cache',
                reason: 'failed all 3 runs on this branch'
            });
            const b2 = Object.assign(blocker('BetaTest.testTwo', 'occ-2'), {
                testId: '1002', suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9103, suiteName: 'PDS',
                reason: 'failed all 3 runs on this branch'
            });
            page.route('/api/analyze', { body: verdict({ blockers: [b1, b2], prEvidenceHash: 'h1' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [
                        { name: b1.name, suite: b1.suite, suiteName: b1.suiteName },
                        { name: b2.name, suite: b2.suite, suiteName: b2.suiteName }
                    ],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('new'));

            const panel = page.el('deltaPanel');
            const tcHref = 'https://ci2.example/buildConfiguration/IgniteTests24Java8_Cache/9102?buildTab=tests&expandTestHistorySection=true#testNameId1001';
            const tcLink = page.el('tcLink1');
            tcLink.href = tcHref;
            tcLink.focus();
            panel.contains = el => el === tcLink;

            const writesBeforeSame = panel.htmlWrites;
            page.route('/api/analyze', { body: verdict({ blockers: [b1, b2], prEvidenceHash: 'h2' }) });
            await page.run('analyze')(13575, true);
            await page.settle();
            const unchangedSkippedDomWrite = panel.htmlWrites === writesBeforeSame;
            const unchangedKeptFocus = page.run('document').activeElement === tcLink;

            const freshTcLink = page.el('tcLink1Fresh');
            freshTcLink.href = tcHref;
            panel.querySelectorAll = sel => sel === 'a' ? [freshTcLink] : [];
            page.route('/api/analyze', { body: verdict({ blockers: [b1], prEvidenceHash: 'h3' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: b1.name, suite: b1.suite, suiteName: b1.suiteName }],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.run('analyze')(13575, true);
            await page.settle();
            const updatedRestoredTcFocus = page.run('document').activeElement === freshTcLink;

            report({ unchangedSkippedDomWrite, unchangedKeptFocus, updatedRestoredTcFocus,
                panelText: panel.textContent });
            """);

        assertThat(out.get("unchangedSkippedDomWrite").asBoolean()).isTrue();
        assertThat(out.get("unchangedKeptFocus").asBoolean()).isTrue();
        assertThat(out.get("updatedRestoredTcFocus").asBoolean()).isTrue();
        assertThat(out.get("panelText").asText()).contains("New blockers (1)", "AlphaTest.testOne")
            .doesNotContain("BetaTest.testTwo");
    }

    @Test
    void sameRunRefreshKeepsFocusedToggleButtonWhenCountsChange() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const b1 = Object.assign(blocker('AlphaTest.testOne', 'occ-1'), {
                testId: '1001', suite: 'IgniteTests24Java8_Cache', suiteBuildId: 9102, suiteName: 'Cache'
            });
            const b2 = Object.assign(blocker('BetaTest.testTwo', 'occ-2'), {
                testId: '1002', suite: 'IgniteTests24Java8_Pds', suiteBuildId: 9103, suiteName: 'PDS'
            });
            page.route('/api/analyze', { body: verdict({ blockers: [b1, b2], prEvidenceHash: 'h1' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [
                        { name: b1.name, suite: b1.suite, suiteName: b1.suiteName },
                        { name: b2.name, suite: b2.suite, suiteName: b2.suiteName }
                    ],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            const newBtn = deltaControl('new');
            await page.keydown('Enter', newBtn);

            const deltaEl = page.el('delta');
            const freshBtn = deltaControl('new');
            deltaEl.contains = el => el === newBtn;
            deltaEl.querySelectorAll = sel => sel === 'button[data-delta-toggle]' ? [freshBtn] : [];

            page.route('/api/analyze', { body: verdict({ blockers: [b1], prEvidenceHash: 'h2' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: b1.name, suite: b1.suite, suiteName: b1.suiteName }],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.run('analyze')(13575, true);
            await page.settle();

            report({
                focusedFreshToggle: page.run('document').activeElement === freshBtn,
                panelOpen: !page.el('deltaPanel').classList.contains('hidden'),
                summary: deltaEl.textContent
            });
            """);

        assertThat(out.get("focusedFreshToggle").asBoolean()).isTrue();
        assertThat(out.get("panelOpen").asBoolean()).isTrue();
        assertThat(out.get("summary").asText()).isEqualTo("Blockers since the previous RunAll: 1 new");
    }

    @Test
    void refreshDoesNotStealFocusMovedElsewhereDuringDeltaFetch() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const b1 = Object.assign(blocker('AlphaTest.testOne', 'occ-1'), {
                testId: '1001', suite: 'IgniteTests24Java8_Cache', suiteBuildId: 9102, suiteName: 'Cache'
            });
            let releaseDelta;
            const waitDelta = new Promise(r => { releaseDelta = r; });
            page.route('/api/analyze', { body: verdict({ blockers: [b1], prEvidenceHash: 'h1' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: b1.name, suite: b1.suite, suiteName: b1.suiteName }],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('new'));

            const panel = page.el('deltaPanel');
            const tcHref = 'https://ci2.example/buildConfiguration/IgniteTests24Java8_Cache/9102?buildTab=tests&expandTestHistorySection=true#testNameId1001';
            const tcLink = page.el('tcLink1');
            const freshTcLink = page.el('tcLink1Fresh');
            tcLink.href = freshTcLink.href = tcHref;
            tcLink.focus();
            panel.contains = el => el === tcLink;
            panel.querySelectorAll = sel => sel === 'a' ? [freshTcLink] : [];

            page.route('/api/analyze', { body: verdict({ blockers: [b1], prEvidenceHash: 'h2' }) });
            page.route('/api/delta', async () => {
                await waitDelta;
                return {
                    body: {
                        delta: {
                            prevBuildId: 9000,
                            latestBuildId: 9001,
                            appeared: [
                                { name: b1.name, suite: b1.suite, suiteName: b1.suiteName },
                                { name: 'org.apache.ignite.GammaTest.testThree', suite: 'PDS', suiteName: 'PDS' }
                            ],
                            fixed: [],
                            persisting: 0
                        },
                        history: []
                    }
                };
            });
            const refreshing = page.run('analyze')(13575, true);
            await page.settle();
            const stillOpenDuringFetch = !panel.classList.contains('hidden');
            page.el('prFilter').focus();
            releaseDelta();
            await refreshing;
            await page.settle();
            const keptFilterFocus = page.run('document').activeElement === page.el('prFilter');

            report({ stillOpenDuringFetch, keptFilterFocus });
            """);

        assertThat(out.get("stillOpenDuringFetch").asBoolean()).isTrue();
        assertThat(out.get("keptFilterFocus").asBoolean()).isTrue();
    }

    @Test
    void buildChangeClosesPanelWithoutCarryingFocusFromOldRun() throws Exception {
        JsonNode out = PageScript.run("index.html", PageScript.SIGNED_IN + CONTROLS + """
            const b1 = Object.assign(blocker('AlphaTest.testOne', 'occ-1'), {
                testId: '1001', suite: 'IgniteTests24Java8_Cache', suiteBuildId: 9102, suiteName: 'Cache'
            });
            page.route('/api/analyze', { body: verdict({ blockers: [b1], prEvidenceHash: 'h1' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9000,
                    latestBuildId: 9001,
                    appeared: [{ name: b1.name, suite: b1.suite, suiteName: b1.suiteName }],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.load('?pr=13575');
            await page.mouse('click', deltaControl('new'));

            const panel = page.el('deltaPanel');
            const tcHref = 'https://ci2.example/buildConfiguration/IgniteTests24Java8_Cache/9102?buildTab=tests&expandTestHistorySection=true#testNameId1001';
            const oldLink = page.el('oldTcLink');
            const newRunLink = page.el('newRunTcLink');
            oldLink.href = newRunLink.href = tcHref;
            oldLink.focus();
            panel.contains = el => el === oldLink;
            panel.querySelectorAll = sel => sel === 'a' ? [newRunLink] : [];

            page.route('/api/analyze', { body: verdict({ buildId: 9050, blockers: [b1], prEvidenceHash: 'h3' }) });
            page.route('/api/delta', { body: {
                delta: {
                    prevBuildId: 9001,
                    latestBuildId: 9050,
                    appeared: [{ name: b1.name, suite: b1.suite, suiteName: b1.suiteName }],
                    fixed: [],
                    persisting: 0
                },
                history: []
            } });
            await page.run('analyze')(13575, false);
            await page.settle();

            report({
                closedOnNewBuild: panel.classList.contains('hidden'),
                didNotFocusNewRunLink: page.run('document').activeElement !== newRunLink
            });
            """);

        assertThat(out.get("closedOnNewBuild").asBoolean()).isTrue();
        assertThat(out.get("didNotFocusNewRunLink").asBoolean()).isTrue();
    }
}
