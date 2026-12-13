package com.github.igniteprchecker.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.EffectiveConfig;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.PrCommands;
import com.github.igniteprchecker.jira.StandingVisas;
import com.github.igniteprchecker.persist.CacheStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Health followed the log alone. Warmer failures are logged at debug, and a job that hangs or stops logs nothing,
 * so a sweep stuck for hours, a dead command poll or a warm cycle "warming…" forever all left the dot green, and
 * the owner learned of it from users.
 */
class ServiceHealthTest {
    private static final long NOW = 1_800_000_000_000L;

    private static final LogTracker.Snapshot CLEAN_LOG = new LogTracker.Snapshot(0, 0, 0, 0, 0, List.of());

    private static final CacheStore.Status SAVING = new CacheStore.Status(true, true, null, List.of(), Map.of(),
        "cache-2027-01-15.zip");

    private static long ago(Duration d) {
        return NOW - d.toMillis();
    }

    /**
     * Started an hour ago; every job ran on time, one PR of 50 failed in the last warm cycle; two users with
     * standing options, their tokens pooled.
     */
    private static ServiceHealth.Clocks onTime() {
        return new ServiceHealth.Clocks(ago(Duration.ofHours(1)), ago(Duration.ofMinutes(12)),
            ago(Duration.ofMinutes(1)), true, ago(Duration.ofMinutes(4)), 50, 1, 2, 2);
    }

    private static ServiceHealth.Report assess(ServiceHealth.Clocks clocks) {
        return ServiceHealth.assess(CLEAN_LOG, clocks, SAVING, List.of(), NOW);
    }

    @Test
    void jobsRunningOnTimeKeepItGreen() {
        assertThat(assess(onTime())).isEqualTo(new ServiceHealth.Report("ok", "ok", List.of()));
    }

    @Test
    void aSweepThatHangsOrStopped() {
        ServiceHealth.Clocks c = onTime();

        assertThat(assess(new ServiceHealth.Clocks(c.startedAt(), ago(Duration.ofMinutes(26)), c.lastPollAt(),
            c.warming(), c.warmStartedAt(), c.warmTried(), c.warmFailed(), c.pooledTokens(), c.enrolled())))
            .isEqualTo(new ServiceHealth.Report("error", "ok",
                List.of(new ServiceHealth.Problem("error", "standing sweep last started 26 min ago"))));
    }

    @Test
    void aCommandPollThatHangsOrStopped() {
        ServiceHealth.Clocks c = onTime();

        assertThat(assess(new ServiceHealth.Clocks(c.startedAt(), c.lastSweepAt(), ago(Duration.ofMinutes(6)),
            c.warming(), c.warmStartedAt(), c.warmTried(), c.warmFailed(), c.pooledTokens(), c.enrolled())).problems())
            .containsExactly(new ServiceHealth.Problem("error", "PR command poll last started 6 min ago"));
    }

    @Test
    void aWarmCycleThatHangs() {
        ServiceHealth.Clocks c = onTime();

        assertThat(assess(new ServiceHealth.Clocks(c.startedAt(), c.lastSweepAt(), c.lastPollAt(), true,
            ago(Duration.ofMinutes(16)), c.warmTried(), c.warmFailed(), c.pooledTokens(), c.enrolled())).problems())
            .containsExactly(new ServiceHealth.Problem("error", "warm cycle running for 16 min"));
    }

    /** TeamCity answering 503 to every call: the warmer counts each PR as failed and logs nothing above debug. */
    @Test
    void aWarmCycleInWhichNearlyEveryPrFailed() {
        assertThat(afterWarmCycle(0, 0, 50).problems()).containsExactly(
            new ServiceHealth.Problem("error", "the last warm cycle failed on 50 of the 50 PRs it tried"));
        assertThat(afterWarmCycle(1, 3, 46).problems()).extracting(ServiceHealth.Problem::text).containsExactly(
            "the last warm cycle failed on 46 of the 50 PRs it tried");
        assertThat(afterWarmCycle(10, 30, 10).health()).isEqualTo("warn");
        assertThat(afterWarmCycle(10, 39, 1).health()).isEqualTo("ok");
    }

    private static ServiceHealth.Report afterWarmCycle(int recomputed, int cached, int failed) {
        Warmer warmer = mock(Warmer.class);
        when(warmer.lastWarmed()).thenReturn(recomputed);
        when(warmer.lastCached()).thenReturn(cached);
        when(warmer.lastFailed()).thenReturn(failed);
        when(warmer.pooledTokens()).thenReturn(2);
        StandingVisas standing = mock(StandingVisas.class);
        when(standing.lastSweepAt()).thenReturn(System.currentTimeMillis());
        when(standing.enrolledCount()).thenReturn(2);
        PrCommands commands = mock(PrCommands.class);
        when(commands.lastPollAt()).thenReturn(System.currentTimeMillis());
        CacheStore store = mock(CacheStore.class);
        when(store.status()).thenReturn(SAVING);

        return new ServiceHealth(warmer, standing, commands, store, mock(EffectiveConfig.class)).report(CLEAN_LOG,
            System.currentTimeMillis());
    }

    @Test
    void anEmptyTokenPoolWhileUsersHaveStandingOptions() {
        ServiceHealth.Clocks c = onTime();

        ServiceHealth.Report report = assess(new ServiceHealth.Clocks(c.startedAt(), c.lastSweepAt(),
            c.lastPollAt(), false, c.warmStartedAt(), c.warmTried(), c.warmFailed(), 0, 2));

        assertThat(report.health()).isEqualTo("warn");
        assertThat(report.problems()).extracting(ServiceHealth.Problem::text).containsExactly(
            "no TeamCity token in the pool though 2 users have standing options: background warming and run "
                + "tracking are paused");
        assertThat(assess(new ServiceHealth.Clocks(c.startedAt(), c.lastSweepAt(), c.lastPollAt(), false,
            c.warmStartedAt(), c.warmTried(), c.warmFailed(), 0, 1)).problems()).extracting(ServiceHealth.Problem::text)
            .containsExactly("no TeamCity token in the pool though 1 user has standing options: background warming "
                + "and run tracking are paused");
    }

    @Test
    void anEmptyPoolWithNobodyEnrolledIsNormal() {
        ServiceHealth.Clocks c = onTime();

        assertThat(assess(new ServiceHealth.Clocks(c.startedAt(), c.lastSweepAt(), c.lastPollAt(), false,
            c.warmStartedAt(), c.warmTried(), c.warmFailed(), 0, 0)).health()).isEqualTo("ok");
    }

    @Test
    void jobsThatHaveNotRunYetAreLateOnlyCountingFromTheStart() {
        ServiceHealth.Clocks fresh = new ServiceHealth.Clocks(ago(Duration.ofMinutes(3)), 0, 0, false, 0, 0, 0, 0, 0);
        ServiceHealth.Clocks stuck = new ServiceHealth.Clocks(ago(Duration.ofMinutes(30)), 0, 0, false, 0, 0, 0, 0, 0);

        assertThat(assess(fresh).health()).isEqualTo("ok");
        assertThat(assess(stuck).problems()).extracting(ServiceHealth.Problem::text).containsExactly(
            "standing sweep has not run in the 30 min since the start",
            "PR command poll has not run in the 30 min since the start");
    }

    @Test
    void stateThatCouldNotBeReadOrSaved() {
        CacheStore.Status broken = new CacheStore.Status(true, true, null,
            List.of(new CacheStore.Unreadable("standing-visas.json", "standing-visas.json.bad-20270115-101500")),
            Map.of("pr-commands.json", "java.io.IOException: No space left on device"), null);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), broken, List.of(), NOW);

        assertThat(report.health()).isEqualTo("error");
        assertThat(report.problems()).extracting(ServiceHealth.Problem::text).containsExactly(
            "standing-visas.json could not be read at startup; kept as standing-visas.json.bad-20270115-101500, "
                + "its state started empty",
            "saving pr-commands.json fails: java.io.IOException: No space left on device");
    }

    @Test
    void snapshotsOffThoughEnabled() {
        CacheStore.Status off = new CacheStore.Status(true, false, "directory /opt/ignite-pr-checker/cache is not "
            + "writable", List.of(), Map.of(), null);
        CacheStore.Status disabled = new CacheStore.Status(false, false, "disabled (persist.enabled=false)",
            List.of(), Map.of(), null);

        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), off, List.of(), NOW).problems()).containsExactly(
            new ServiceHealth.Problem("warn", "snapshots are off (directory /opt/ignite-pr-checker/cache is not "
                + "writable): a restart loses all state"));
        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), disabled, List.of(), NOW).health()).isEqualTo("ok");
    }

    @Test
    void aProblemDoesNotSoftenAnErrorInTheLog() {
        LogTracker.Snapshot erred = new LogTracker.Snapshot(1, 0, 0, ago(Duration.ofMinutes(5)), 0, List.of());
        ServiceHealth.Clocks c = onTime();

        ServiceHealth.Report report = ServiceHealth.assess(erred, new ServiceHealth.Clocks(c.startedAt(),
            c.lastSweepAt(), c.lastPollAt(), false, c.warmStartedAt(), c.warmTried(), c.warmFailed(), 0, 2), SAVING,
            List.of(), NOW);

        assertThat(report.health()).isEqualTo("error");
        assertThat(report.logHealth()).isEqualTo("error");
        assertThat(report.problems()).extracting(ServiceHealth.Problem::level).containsExactly("warn");
    }

    /** GITHUB_TOKEN revoked after the start: every comment, edit and reaction of the checker failed unseen. */
    @Test
    void aGithubTokenGithubRefusesIsAnError() {
        GithubClient github = mock(GithubClient.class);
        when(github.appAccount()).thenReturn(new GithubClient.AppAccount("refused", "ignite-pr-checker-bot", false));
        Warmer warmer = mock(Warmer.class);
        when(warmer.pooledTokens()).thenReturn(2);
        StandingVisas standing = mock(StandingVisas.class);
        when(standing.lastSweepAt()).thenReturn(System.currentTimeMillis());
        PrCommands commands = mock(PrCommands.class);
        when(commands.lastPollAt()).thenReturn(System.currentTimeMillis());
        CacheStore store = mock(CacheStore.class);
        when(store.status()).thenReturn(SAVING);

        ServiceHealth.Report report = new ServiceHealth(warmer, standing, commands, store, mock(EffectiveConfig.class),
            github).report(CLEAN_LOG, System.currentTimeMillis());

        assertThat(report).isEqualTo(new ServiceHealth.Report("error", "ok", List.of(new ServiceHealth.Problem("error",
            "GitHub refuses GITHUB_TOKEN: every comment, edit and reaction of the checker in PRs fails"))));
    }

    /**
     * GITHUB_TOKEN expires in five days and its account can push to the checker's own repo: GitHub said so at the last
     * check, and only a restart's log line or none told the operator.
     */
    @Test
    void whatTheCheckOfGithubTokenFoundWrongIsAProblem() {
        GithubClient.AppAccount app = new GithubClient.AppAccount("ok", "ignite-pr-checker", false, 234567L, List.of(
            new GithubClient.AppAccount.Check("ok", "classic token, scopes: public_repo"),
            new GithubClient.AppAccount.Check("warn", "GITHUB_TOKEN expires on 2026-10-19, in 5 days: make a new one"),
            new GithubClient.AppAccount.Check("unknown", "GitHub did not say whether the app account can push to "
                + "apache/ignite"),
            new GithubClient.AppAccount.Check("warn",
                "the app account can push to anton-vinogradov/ignite-pr-checker")));

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), app, NOW);

        assertThat(report).isEqualTo(new ServiceHealth.Report("warn", "ok", List.of(
            new ServiceHealth.Problem("warn", "GITHUB_TOKEN expires on 2026-10-19, in 5 days: make a new one"),
            new ServiceHealth.Problem("warn", "the app account can push to anton-vinogradov/ignite-pr-checker"))));
    }

    /** A token that cannot write fails every reply of the app account: red, as a refused one. */
    @Test
    void aGithubTokenThatCannotWriteIsAnError() {
        GithubClient.AppAccount app = new GithubClient.AppAccount("ok", "ignite-pr-checker", false, 234567L, List.of(
            new GithubClient.AppAccount.Check("error", "GITHUB_TOKEN is a fine-grained token, which cannot write")));

        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), app, NOW).health()).isEqualTo("error");
    }

    /**
     * One account writes every user's comments: GitHub making it wait, or refusing it for a block or a locked PR, and
     * the cap of its writes for a PR, were seen only in the log.
     */
    @Test
    void writesOfTheAppAccountThatWaitOrFailAreAProblem() {
        long until = NOW + 600_000;
        GithubClient.WriteState waiting = new GithubClient.WriteState(until, null, 0, List.of("PR 13800"));
        GithubClient.WriteState refused = new GithubClient.WriteState(0, "GitHub answered 403 to a write: blocked",
            NOW, List.of());

        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, waiting, NOW)).isEqualTo(
            new ServiceHealth.Report("warn", "ok", List.of(
                new ServiceHealth.Problem("warn", "GitHub rate-limits the writes of the app account until "
                    + java.time.Instant.ofEpochMilli(until) + ": they wait and go out then"),
                new ServiceHealth.Problem("warn", "the writes of the app account reached their hourly cap for PR"
                    + " 13800: the rest wait"))));
        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, refused, NOW).problems())
            .containsExactly(new ServiceHealth.Problem("error", "GitHub answered 403 to a write: blocked — the account"
                + " may be blocked, or the PR locked"));
        assertThat(ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null,
            new GithubClient.WriteState(0, null, 0, List.of()), NOW).health()).isEqualTo("ok");
    }

    /** A fresh install left APP_PUBLIC_URL empty: every link it posted led nowhere, and only the log said so, once. */
    @Test
    void aSettingThatIsNotAsMeantKeepsItAmber() {
        EffectiveConfig config = mock(EffectiveConfig.class);
        when(config.problems()).thenReturn(List.of("APP_PUBLIC_URL is empty"));

        ServiceHealth.Report report = new ServiceHealth(mock(Warmer.class), mock(StandingVisas.class),
            mock(PrCommands.class), mock(CacheStore.class), config).report(CLEAN_LOG, System.currentTimeMillis());

        assertThat(report).isEqualTo(new ServiceHealth.Report("warn", "ok",
            List.of(new ServiceHealth.Problem("warn", "APP_PUBLIC_URL is empty"))));
    }

    @Test
    void staleWarmerWithPooledTokensWarns() {
        ServiceHealth.Clocks base = onTime();
        ServiceHealth.Clocks c = new ServiceHealth.Clocks(ago(Duration.ofHours(2)), base.lastSweepAt(),
            base.lastPollAt(), false, base.warmStartedAt(), 50, 0, 2, 2);
        ServiceHealth.Background bg = new ServiceHealth.Background(true, ago(Duration.ofMinutes(45)),
            ago(Duration.ofSeconds(10)), ago(Duration.ofMinutes(2)), ago(Duration.ofMinutes(2)), 100, 0);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, c, SAVING, List.of(), null, null, bg, NOW);

        assertThat(report.health()).isEqualTo("warn");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("warn", "warmer last finished 45 min ago"));
    }

    @Test
    void staleBuildWatcherErrors() {
        ServiceHealth.Background bg = new ServiceHealth.Background(false, 0, ago(Duration.ofMinutes(5)),
            ago(Duration.ofMinutes(2)), ago(Duration.ofMinutes(2)), 100, 0);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, null, bg, NOW);

        assertThat(report.health()).isEqualTo("error");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("error", "build watcher last refreshed 5 min ago"));
    }

    @Test
    void staleMasterSuiteScanWarns() {
        ServiceHealth.Background bg = new ServiceHealth.Background(false, 0, ago(Duration.ofSeconds(10)),
            ago(Duration.ofMinutes(20)), ago(Duration.ofMinutes(2)), 100, 0);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, null, bg, NOW);

        assertThat(report.health()).isEqualTo("warn");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("warn", "master suite scan last ran 20 min ago"));
    }

    @Test
    void staleFlakyStatsHarvestWarns() {
        ServiceHealth.Background bg = new ServiceHealth.Background(false, 0, ago(Duration.ofSeconds(10)),
            ago(Duration.ofMinutes(2)), ago(Duration.ofMinutes(18)), 100, 0);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, null, bg, NOW);

        assertThat(report.health()).isEqualTo("warn");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("warn", "flaky stats harvest last ran 18 min ago"));
    }

    @Test
    void highTeamCityHourlyFailureRateWarns() {
        ServiceHealth.Background bg = new ServiceHealth.Background(false, 0, ago(Duration.ofSeconds(10)),
            ago(Duration.ofMinutes(2)), ago(Duration.ofMinutes(2)), 100, 8);

        ServiceHealth.Report report = ServiceHealth.assess(CLEAN_LOG, onTime(), SAVING, List.of(), null, null, bg, NOW);

        assertThat(report.health()).isEqualTo("warn");
        assertThat(report.problems()).containsExactly(
            new ServiceHealth.Problem("warn", "TeamCity failed 8 of 100 calls in the last hour"));
    }
}
