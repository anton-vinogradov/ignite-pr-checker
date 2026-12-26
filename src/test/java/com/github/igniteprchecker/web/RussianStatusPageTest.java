package com.github.igniteprchecker.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.Jackson2Defaults;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A user who chose Russian in ⚙ read the status page in English: its cards, its problems, its log notes and the server's
 * texts on it. The page now asks the server which language its signed-in reader chose, and an operator and another
 * signed-in reader both read it in Russian: no English phrase is left but the log, which stays as the service wrote it,
 * and the names. A reader without a login reads it in English, as before.
 */
class RussianStatusPageTest {
    private static final ObjectMapper JSON = Jackson2Defaults.mapper();

    /** The log lines of the scenario: the service's log stays English. */
    private static final List<String> LOG = List.of("PR 13655 skipped: TeamCity rejected the token of nsamelchev",
        "TeamCity answered 502 for the history of a test", "Bad request: missing suite");

    /** The GitHub scopes and TeamCity suite name in the status response keep their original names. */
    private static final List<String> NAMES = List.of("repo, workflow", "Thin client: Python",
        "apache/ignite-python-thin-client", "apache/ignite");

    /** The parts of the page a script writes, and the tooltips in them. */
    private static final String WRITTEN = """
        const written = ['problems', 'systemCards', 'appCards', 'watcherCards', 'warmerCards', 'tcCards', 'ghCards',
            'ghPollRepos', 'jiraCards', 'logCards', 'tcByStatus', 'logList', 'configList', 'httpCats', 'tcCats',
            'ghCatsApp', 'ghCatsPat', 'jiraCats', 'usersActive', 'usersSeen', 'restartLast', 'flushLast', 'updated'];
        function seen() {
            const attrs = ['title', 'aria-label', 'placeholder'];
            const said = page.staticElements(e => attrs.some(a => e.getAttribute(a) !== null))
                .flatMap(e => attrs.map(a => e.getAttribute(a)).filter(v => v !== null));
            return { texts: Object.assign({ page: page.text(page.run('document.body')),
                    health: page.el('healthDot').title, tab: page.run('document.title') },
                Object.fromEntries(said.map((v, i) => ['attribute ' + i, v]))),
                html: written.map(id => page.el(id).innerHTML).join('\\n'),
                cards: Object.fromEntries(written.map(id => [id, page.el(id).textContent.replace(/\\u00a0/g, ' ')])) };
        }
        """;

    /** The status an operator gets of a service with something wrong in each part, as /api/status sends it. */
    private static String operatorsStatus() throws Exception {
        return "const PROBLEMS = " + JSON.writeValueAsString(StatusTexts.problems()) + ";\n"
            + "const CHECKS = " + JSON.writeValueAsString(StatusTexts.checks()) + ";\n"
            + "const SETTINGS = " + JSON.writeValueAsString(StatusTexts.SETTINGS) + ";\n"
            + "const LOG = " + JSON.writeValueAsString(LOG) + ";\n" + """
            page.el('tcStack').getContext = () => new Proxy({}, {
                get: (target, name) => name === 'measureText' ? () => ({ width: 30 }) : () => {} });
            page.run('document.title = "Ignite PR Checker — Status"');
            const MIN = 60000, DAY = 86400000;
            const hour = (total, fail) => ({ total, ok: total - fail, fail, avgLatencyMs: 420, maxLatencyMs: 2900 });
            const calls = (total, fail) => ({ total, fail, avgLatencyMs: 120 });
            const status = { version: '1.38.0', commit: 'abcdef1234567', dirty: true, signedIn: true, operator: true,
                operatorsNamed: true, uptimeSeconds: 200000, startedAt: page.now() - 60 * MIN, health: 'error',
                logHealth: 'error', healthProblems: PROBLEMS,
                teamcity: { lastHour: hour(1234, 34), sinceStart: 54321, byStatusHour: { '0': 2, '502': 3 },
                    byStatus: { '502': 7 }, byCategory: { history: calls(300, 2) },
                    perMinuteByCategory: { history: [1, 2, 3] } },
                github: { lastHour: hour(12, 1), sinceStart: 999,
                    byCategory: { prs: calls(10, 1), 'pat:tokenCheck': calls(2, 0) } },
                jira: { lastHour: hour(3, 0), sinceStart: 12, byCategory: { visa: calls(3, 0) } },
                http: { byCategory: { '/api/analyze': { total: 40, fail: 0, avgLatencyMs: 700, maxLatencyMs: 2100 } } },
                jvm: { heapUsedMb: 300, heapMaxMb: 512, heapPeakMb: 280, rssMb: 700, rssPeakMb: 800, hostMemMb: 4096,
                    threads: 40, cpus: 2, systemCpuPct: 55, processCpuPct: 20, loadAverage: 1.25,
                    heapDump: { writtenAt: page.now() - 60 * MIN, deletedAt: page.now() + 2 * DAY } },
                app: { openPrs: 21, stars: 12, githubRate: { limit: 5000, remaining: 4800 },
                    githubAccount: { state: 'ok', login: 'ignite-pr-checker', checks: CHECKS },
                    githubWrites: { pausedUntil: page.now() + 10 * MIN, refused: 'GitHub answered 403 to a write: '
                        + 'Forbidden', refusedAt: page.now() - MIN, capped: ['PR 13575', 'user alice'] },
                    pooledTokens: 2, resultsCached: 31, historyCached: 1, lastWarmed: 12, lastCached: 30,
                    lastFailed: 2, lastWarmCycleAt: page.now() - 2 * MIN, lastCycleMs: 4500, firstCycleMs: 90000,
                    cyclesCompleted: 5, warmerRunning: false },
                persistence: { enabled: true, active: true, unreadable: [{ file: 'pr-commands.json',
                    keptAs: 'pr-commands.json.unreadable-20261007-115900' }],
                    failingSaves: { 'users.json': 'java.nio.file.AccessDeniedException: /var/cache/users.json' } },
                watcher: { tracked: 3, chains: 1, suites: 2, lastRefreshAt: page.now() - 30000, lastRefreshMs: 850,
                    chainFinishes: 4, standingEnrolled: 3, standingPosted: 1, standingLastSweepAt: page.now() - 2 * MIN,
                    standingLastSweepMs: 3200, prCommands: 2, prCommandsLastPollAt: 0,
                    prCommandsFirstPollAt: page.now() - 5 * MIN, prCommandsRepo: 'apache/ignite',
                    prCommandsClients: [{ key: 'python', label: 'Python', repo: 'apache/ignite-python-thin-client', suite: 'Thin client: Python' }],
                    prCommandPolls: [
                        { repo: 'apache/ignite', disabled: false, stale: true, lastSuccessAt: page.now() - 8 * MIN,
                            lastFailureAt: page.now() - MIN, failed: true, truncated: true, pendingReplies: 2,
                            pendingReactions: 1, oldestPendingAt: page.now() - 12 * MIN },
                        { repo: 'apache/ignite-python-thin-client', disabled: true, stale: false,
                            lastSuccessAt: page.now() - 3 * MIN, lastFailureAt: 0, failed: false, truncated: false,
                            pendingReplies: 0, pendingReactions: 1, oldestPendingAt: page.now() - 40000 }],
                    suiteFix: { users: 3, acting: 1, pushed: 1, lastSweepAt: page.now() - 2 * MIN },
                    waitingAfterKeyChange: 2 },
                log: { errors: 1, warnings: 1, clientMistakes: 1, lastErrorAt: page.now() - 10 * MIN,
                    lastWarningAt: page.now() - 20 * MIN, recent: [
                        { t: page.now() - 10 * MIN, level: 'ERROR', logger: 'TcClient', message: LOG[1] },
                        { t: page.now() - 20 * MIN, level: 'WARN', logger: 'StandingVisas', message: LOG[0] },
                        { t: page.now() - 2 * DAY, level: 'WARN', logger: 'ApiExceptionHandler', message: LOG[2],
                            client: true }] },
                admin: { last: { restart: { by: 'avinogradov', at: page.now() - 120 * MIN },
                    flush: { by: 'alice', at: page.now() - 2 * MIN } } },
                config: SETTINGS };
            page.route('/api/status', { body: status });
            page.route('/api/users', { body: [
                { name: 'alice', lastSeen: page.now() - MIN, logins: 3, firstSeen: page.now() - 5 * DAY },
                { name: 'bob', lastSeen: page.now() - 2 * DAY, logins: 1, firstSeen: page.now() - 40 * DAY }] });
            """;
    }

    private static String russian() throws Exception {
        return "const CATALOG = " + Files.readString(Path.of("src/main/resources/static/ru.json"), UTF_8) + ";\n" + """
            page.route('/ru.json', { body: CATALOG });
            page.route('/api/page-language', { body: { lang: 'ru' } });
            """;
    }

    @Test
    void anOperatorReadsTheWholePageInRussian() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + russian() + WRITTEN + """
            await page.load('');
            page.el('tabUsers').listeners.click[0]();
            await page.settle();
            const own = page.staticElements(e => !e.written)
                .flatMap(e => e.childNodes.filter(n => n.nodeType === 3).map(n => n.nodeValue)).join('<>');
            report(Object.assign(seen(), { lang: page.run('document.documentElement.getAttribute("lang")'),
                me: page.fetches('/api/me').length, own }));
            """);

        assertThat(untranslated(out)).isEmpty();
        assertThat(SplitUnits.in(out.get("html").asText() + "<>" + out.get("own").asText())).isEmpty();
        JsonNode cards = out.get("cards");
        assertThat(cards.get("watcherCards").asText()).contains(
            "Постоянные опции3 пользователя с включённой опцией · отправлено виз в JIRA: 1 · обход 2 мин назад (3,2 с)",
            "Команды в PR2 команды обработаны · опрос — ни разу · в apache/ignite,"
                + " apache/ignite-python-thin-client",
            "Тесты, добавленные в сьюты1 коммит · 3 пользователя с включённой опцией · 2 на паузе · обход 2 мин назад",
            "Нужны новые токены2 пользователя, чьи опции ждут");
        assertThat(cards.get("systemCards").asText()).contains("Аптайм2 д 7 ч 33 мин", "Средняя нагрузка1,25 на 2 CPU",
            "Не хватило памяти1 ч назад", "Снапшоты2 проблемы");
        assertThat(cards.get("problems").asText()).contains("постоянный обход последний раз начинался 30 мин назад",
            "в пуле нет токена TeamCity, хотя у 3 пользователей есть постоянные опции",
            "pr-commands.json не прочитался при запуске",
            "опрос PR-команд в apache/ignite упёрся в предел 10 страниц комментариев и догоняет очередь");
        assertThat(cards.get("ghPollRepos").asText()).contains(
            "apache/igniteсбой опроса · последний успех 8 мин назад · предел 10 страниц — догоняет очередь"
                + " · 2 ответа, 1 реакция в очереди (ждёт 12 мин)",
            "apache/ignite-python-thin-clientвыключен · последний успех 3 мин назад · 1 реакция в очереди (ждёт 40 с)");
        assertThat(cards.get("logList").asText()).contains(LOG.get(0), "— сервис запущен 7 окт. 11:00 —");
        assertThat(cards.get("usersActive").asText())
            .isEqualTo("aliceпоследняя активность 60 с назад · вход выполнен 3 раза · первый визит 5 дней назад");
        assertThat(cards.get("restartLast").asText()).isEqualTo("последний перезапуск: avinogradov · 2 ч назад");
        assertThat(cards.get("updated").asText()).as("a clock time, not the PR page's \"updated 5 minutes ago\"")
            .isEqualTo("обновлено в 12:00:00");
        assertThat(out.get("html").asText()).contains("<span class=\"logmsg\" lang=\"en\">" + LOG.get(1) + "</span>",
            "<span class=\"loglogger\" lang=\"en\" title=\"TcClient\">TcClient</span>");
        assertThat(out.get("texts").get("tab").asText()).isEqualTo("Ignite PR Checker — Статус");
        assertThat(out.get("lang").asText()).isEqualTo("ru");
        assertThat(out.get("me").asInt()).as("asking for the language enters no login").isZero();
    }

    /**
     * The big number of a card stands right before the words under it. The Russian words of the GitHub, JIRA and log
     * cards started with "ошибок: 0", so 3 calls without failures read "3 ошибок: 0". A dot now stands between them,
     * as on the card of threads.
     */
    @Test
    void theNumberOfACardDoesNotRunIntoTheWordsAfterIt() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + russian() + WRITTEN + """
            await page.load('');
            report(seen());
            """);

        JsonNode cards = out.get("cards");
        assertThat(cards.get("ghCards").asText()).contains("GitHub (1 ч)12 · ошибок: 1 · всего 999",
            "Токен приложения (1 ч)10 · ошибок: 1 · вызовы сервера");
        assertThat(cards.get("jiraCards").asText()).contains("JIRA (1 ч)3 · ошибок: 0 · всего 12");
        assertThat(cards.get("logCards").asText())
            .isEqualTo("Проблемы в логе1 · предупреждений: 1 · неверных запросов: 1 · с запуска");
    }

    /**
     * GitHub refused the app account's token and one of its writes. The two cards share the word for it, and
     * "отвергнут" did not agree with "Записи приложения"; "отказ" fits both.
     */
    @Test
    void theAppAccountAndItsWritesReadTheSameRefusal() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + russian() + WRITTEN + """
            status.app.githubAccount = { state: 'refused' };
            await page.load('');
            report(seen());
            """);

        assertThat(out.get("cards").get("ghCards").asText()).contains(
            "Аккаунт приложенияотказ GitHub отвергает GITHUB_TOKEN",
            "Записи приложенияотказ GitHub ответил 403 на запись: Forbidden");
    }

    /**
     * The server answers in English: an operator's action that someone else tried, and why snapshots are off. The
     * page puts both into Russian.
     */
    @Test
    void theServersAnswersReadInRussian() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + russian() + WRITTEN + """
            Object.assign(status, { operator: false });
            status.persistence = { enabled: true, active: false, off: %s };
            page.route('/api/restart', { status: 403, body: { error: %s } }, 'POST');
            page.route('/api/flush-caches', { status: 403, body: { error: %s } }, 'POST');
            await page.load('');
            await page.el('restartBtn').listeners.click[0]();
            await page.el('flushBtn').listeners.click[0]();
            await page.settle();
            const shown = seen();
            Object.assign(shown.texts, { restart: page.el('restartMsg').textContent,
                flush: page.el('flushMsg').textContent });
            report(shown);
            """.formatted(JSON.writeValueAsString(StatusTexts.SNAPSHOTS_OFF.get(1)),
            JSON.writeValueAsString(StatusTexts.refusal(AdminActions.Action.RESTART)),
            JSON.writeValueAsString(StatusTexts.refusal(AdminActions.Action.FLUSH))));

        assertThat(untranslated(out)).isEmpty();
        assertThat(out.get("texts").get("restart").asText()).isEqualTo("Перезапускать сервис может только оператор.");
        assertThat(out.get("texts").get("flush").asText()).isEqualTo("Сбрасывать кэши может только оператор.");
        assertThat(out.get("cards").get("systemCards").asText())
            .contains("Снапшотывыключены в каталог /var/cache/ignite-pr-checker нельзя писать");
    }

    /** A signed-in reader who is not an operator: the counts of the log, the problems and settings without dates. */
    @Test
    void anotherSignedInReaderReadsItInRussianToo() throws Exception {
        String withoutDates = "PROBLEMS.splice(0, PROBLEMS.length, ..." + JSON.writeValueAsString(
            StatusTexts.problemsWithoutDates()) + ");\nCHECKS.splice(0, CHECKS.length, ..."
            + JSON.writeValueAsString(StatusTexts.checksWithoutDates()) + ");\n";
        JsonNode out = PageScript.run("status.html", operatorsStatus() + withoutDates + russian() + WRITTEN + """
            Object.assign(status, { operator: false });
            delete status.admin;
            delete status.watcher.waitingAfterKeyChange;
            status.log.recent = [];
            status.config = Object.assign({}, SETTINGS, { PRC_ADMINS: '2 names, shown to operators only' });
            await page.load('');
            report(seen());
            """);

        assertThat(untranslated(out)).isEmpty();
        assertThat(out.get("cards").get("logList").asText()).isEqualTo("Сообщения видят только операторы.");
        assertThat(out.get("cards").get("configList").asText()).contains("PRC_ADMINS2 имени, их видят только операторы",
            "SERVER_ADDRESSне задан (все интерфейсы)");
        assertThat(out.get("cards").get("problems").asText())
            .contains("GITHUB_TOKEN истекает через 14 дней или раньше: оператору надо его заменить");
    }

    /** Russian was chosen at the last opening, but the reader is not logged in now: the page is English. */
    @Test
    void aReaderWithoutALoginReadsItInEnglish() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + WRITTEN + """
            Object.assign(status, { signedIn: false, operator: false });
            page.route('/api/page-language', { body: { lang: 'en' } });
            page.route('/ru.json', { body: {} });
            page.run('localStorage.setItem("lang", "ru"); document.documentElement.setAttribute("data-lang-hint", "ru")');
            await page.load('');
            report(Object.assign(seen(), { hint: page.run('document.documentElement.getAttribute("data-lang-hint")'),
                stored: page.run('localStorage.getItem("lang")') }));
            """);

        assertThat(out.get("cards").get("watcherCards").asText()).contains("Standing options3 users with an option on");
        assertThat(out.get("cards").get("updated").asText()).startsWith("updated at 12:00:00");
        assertThat(out.get("texts").get("tab").asText()).isEqualTo("Ignite PR Checker — Status");
        assertThat(out.get("hint").isNull()).isTrue();
        assertThat(out.get("stored").isNull()).isTrue();
    }

    /** The status may come before the catalog: the cards wait for the language, or they would stay English. */
    @Test
    void theCardsWaitForTheLanguage() throws Exception {
        JsonNode out = PageScript.run("status.html", operatorsStatus() + russian() + """
            const ticks = async n => { for (let i = 0; i < n; i++) await new Promise(r => setImmediate(r)); };
            page.route('/ru.json', async () => { await ticks(20); return { body: CATALOG }; });
            const cards = page.el('systemCards'), drawn = [];
            const write = Object.getOwnPropertyDescriptor(cards, 'innerHTML');
            Object.defineProperty(cards, 'innerHTML', { get: write.get,
                set(v) { drawn.push(String(v)); write.set.call(this, v); } });
            await page.load('');
            await page.settle();
            report({ drawn });
            """);

        assertThat(out.get("drawn")).isNotEmpty().allSatisfy(html -> assertThat(html.asText()).contains("Аптайм")
            .doesNotContain("Uptime"));
    }

    private static List<String> untranslated(JsonNode out) {
        return EnglishLeft.in(out.get("texts"), out.get("html").asText(), NAMES,
            Pattern.compile(String.join("|", LOG.stream().map(Pattern::quote).toList())));
    }
}
