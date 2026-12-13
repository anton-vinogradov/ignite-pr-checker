package com.github.igniteprchecker.tc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.Warmer;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

/**
 * The rerun tracker's poll is what starts early re-runs, settles finished chains and warms their verdicts, yet every
 * test replaced it with a mock, while most fixes of the last months went into exactly that path. Here it runs on
 * answers TeamCity gave for RunAll 9389046 of apache/ignite#13335: a suite failing mid-chain, the chain finishing, a
 * build TeamCity no longer has.
 */
class RerunTrackerRefreshTest {
    private static final int PR = 13335;

    private static final long CHAIN = 9389046L;

    private static final long CACHE1 = 9389100L;

    private static final long RERUN = 9389500L;

    private static final String RUN_ALL = "IgniteTests24Java8_RunAll";

    private final TcClient tc = mock(TcClient.class);

    private final Warmer warmer = mock(Warmer.class);

    private final List<Object> events = new ArrayList<>();

    private final RerunTracker tracker = new RerunTracker(tc, warmer,
        new AnalysisProperties(null, RUN_ALL, null, null, null, null, null), Jackson2Defaults.mapper(), events::add);

    @BeforeEach
    void setUp() {
        when(warmer.borrowToken()).thenReturn("tc");
        when(tc.queuedBuilds("tc")).thenReturn(List.of());
    }

    @Test
    void aSuiteFailingMidChainIsAnnouncedOnce() {
        tracker.record(PR, build(CHAIN, RUN_ALL, "running", null, null));
        when(tc.getChainDepStates("tc", CHAIN)).thenReturn(build(CHAIN, RUN_ALL, "running", null,
            new TcModel.SnapshotDeps(2, List.of(build(CACHE1, "IgniteTests24Java8_Cache1", "finished", "FAILURE", null),
                build(CACHE1 + 1, "IgniteTests24Java8_Cache2", "running", null, null)))));

        tracker.refresh();
        tracker.refresh();

        assertThat(events).containsExactly(new RerunTracker.SuiteFailedMidRun(PR, CHAIN, "IgniteTests24Java8_Cache1",
            CACHE1, "Cache 1"));
        assertThat(tracker.newestChainUnderWay(PR)).isEqualTo(CHAIN);
        assertThat(tracker.active()).extracting(RerunTracker.ActiveRerun::buildId).containsExactly(CHAIN, CACHE1 + 1);
    }

    @Test
    void aFinishedChainIsWarmedAndAnnouncedAndLeavesTheTracker() {
        tracker.record(PR, build(CHAIN, RUN_ALL, "running", null, null));
        when(tc.getChainDepStates("tc", CHAIN)).thenReturn(build(CHAIN, RUN_ALL, "finished", "FAILURE", null));

        tracker.refresh();

        verify(warmer).warmPr(PR);
        assertThat(events).containsExactly(new RerunTracker.ChainFinished(PR, CHAIN, false));
        assertThat(tracker.tracks(CHAIN)).isFalse();
        assertThat(tracker.newestChainUnderWay(PR)).isZero();
    }

    /** The PR list reads the chain's state and estimate off the tracker: it asks TeamCity nothing of its own. */
    @Test
    void theChainUnderWayComesWithItsStateAndEstimate() {
        tracker.record(PR, build(CHAIN, RUN_ALL, "queued", null, null));
        tracker.record(PR, build(RERUN, "IgniteTests24Java8_Cache1", "running", null, null));
        when(tc.getBuildState("tc", RERUN)).thenReturn(build(RERUN, "IgniteTests24Java8_Cache1", "running", null, null));
        String queued = tracker.chainUnderWay(PR).map(RerunTracker.ActiveRerun::state).orElse(null);
        when(tc.getChainDepStates("tc", CHAIN)).thenReturn(new TcModel.Build(CHAIN, null, "running", "pull/13335/head",
            RUN_ALL, "https://ci2.example/build/" + CHAIN, null, null, null, null, null,
            new TcModel.BuildType(RUN_ALL, "RunAll"), null, null, new TcModel.RunningInfo(15, 600L, 3900L), null, null,
            null));

        tracker.refresh();

        assertThat(queued).isEqualTo("queued");
        assertThat(tracker.chainUnderWay(PR)).get()
            .extracting(RerunTracker.ActiveRerun::buildId, RerunTracker.ActiveRerun::state,
                RerunTracker.ActiveRerun::leftSec)
            .containsExactly(CHAIN, "running", 3300L);
        assertThat(tracker.chainUnderWay(PR + 1)).as("a PR with no RunAll under way").isEmpty();
    }

    @Test
    void aFinishedReRunRecomputesTheVerdict() {
        tracker.record(PR, build(RERUN, "IgniteTests24Java8_Cache1", "queued", null, null));
        when(tc.getBuildState("tc", RERUN)).thenReturn(build(RERUN, "IgniteTests24Java8_Cache1", "finished", "SUCCESS",
            null));

        tracker.refresh();

        verify(warmer).refreshPr(PR);
        assertThat(events).containsExactly(new RerunTracker.RerunFinished(PR, RERUN));
        assertThat(tracker.hasActive(PR)).isFalse();
    }

    @Test
    void aBuildTeamCityNoLongerHasIsDropped() {
        tracker.record(PR, build(RERUN, "IgniteTests24Java8_Cache1", "queued", null, null));
        when(tc.getBuildState("tc", RERUN)).thenThrow(HttpClientErrorException.create(HttpStatusCode.valueOf(404),
            "Not Found", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        tracker.refresh();

        assertThat(tracker.tracks(RERUN)).isFalse();
        assertThat(events).isEmpty();
        verify(warmer, never()).refreshPr(PR);
    }

    @Test
    void aTeamCityErrorKeepsTheBuildForTheNextLook() {
        tracker.record(PR, build(RERUN, "IgniteTests24Java8_Cache1", "queued", null, null));
        when(tc.getBuildState("tc", RERUN)).thenThrow(HttpServerErrorException.create(HttpStatusCode.valueOf(502),
            "Bad Gateway", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        tracker.refresh();

        assertThat(tracker.tracks(RERUN)).isTrue();
        assertThat(events).isEmpty();
    }

    @Test
    void withoutATokenNothingIsAsked() {
        when(warmer.borrowToken()).thenReturn(null);
        tracker.record(PR, build(CHAIN, RUN_ALL, "running", null, null));

        tracker.refresh();

        verify(tc, never()).getChainDepStates("tc", CHAIN);
        assertThat(tracker.tracks(CHAIN)).isTrue();
    }

    @Test
    void a401RevokesTheDeadTokenAndFinishesTheRefreshOnTheNextOne() {
        when(warmer.borrowToken()).thenReturn("dead-tc", "live-tc");
        tracker.record(PR, build(RERUN, "IgniteTests24Java8_Cache1", "queued", null, null));
        when(tc.getBuildState("dead-tc", RERUN)).thenThrow(HttpClientErrorException.create(
            HttpStatusCode.valueOf(401), "Unauthorized", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));
        when(tc.getBuildState("live-tc", RERUN)).thenReturn(build(RERUN, "IgniteTests24Java8_Cache1", "finished",
            "SUCCESS", null));

        tracker.refresh();

        verify(warmer).revoke("dead-tc");
        verify(warmer).refreshPr(PR);
        assertThat(tracker.tracks(RERUN)).isFalse();
    }

    @Test
    void queuedChainKeepsStartEstimateAlongsideFinishEstimateAndExcludesOtherRunAllFromChildren() {
        long now = System.currentTimeMillis() / 1000;
        String startEst = TcDates.format(now + 300);
        String finishEst = TcDates.format(now + 3900);
        TcModel.Build queuedChain = new TcModel.Build(CHAIN, null, "queued", "pull/13335/head", RUN_ALL,
            "https://ci2.example/build/" + CHAIN, null, null, null, startEst, finishEst,
            new TcModel.BuildType(RUN_ALL, "RunAll"), null, null, null, null, null, null);
        tracker.record(PR, queuedChain);

        assertThat(tracker.chainUnderWay(PR).orElseThrow().startSec()).isBetween(295L, 300L);

        TcModel.Build otherQueuedRunAll = new TcModel.Build(CHAIN + 99, null, "queued", "pull/13335/head", RUN_ALL,
            "https://ci2.example/build/" + (CHAIN + 99), null, null, null, null, TcDates.format(now + 9000),
            new TcModel.BuildType(RUN_ALL, "RunAll"), null, null, null, null, null, null);
        TcModel.Build queuedSuite = new TcModel.Build(CACHE1, null, "queued", "pull/13335/head",
            "IgniteTests24Java8_Cache1", "https://ci2.example/build/" + CACHE1, null, null, null, null,
            TcDates.format(now + 1200), new TcModel.BuildType("IgniteTests24Java8_Cache1", "Cache 1"), null, null,
            null, null, null, null);
        when(tc.queuedBuilds("tc")).thenReturn(List.of(otherQueuedRunAll, queuedSuite));
        when(tc.getChainDepStates("tc", CHAIN)).thenReturn(build(CHAIN, RUN_ALL, "running", null,
            new TcModel.SnapshotDeps(0, List.of())));

        tracker.refresh();

        assertThat(tracker.chainUnderWay(PR).orElseThrow().leftSec()).isBetween(1195L, 1200L);
        assertThat(tracker.active()).extracting(RerunTracker.ActiveRerun::buildId).containsExactly(CHAIN, CACHE1);
    }

    private static TcModel.Build build(long id, String type, String state, String status, TcModel.SnapshotDeps deps) {
        String name = type.equals(RUN_ALL) ? "RunAll" : "Cache " + type.charAt(type.length() - 1);

        return new TcModel.Build(id, status, state, "pull/13335/head", type, "https://ci2.example/build/" + id, null,
            null, null, null, null, new TcModel.BuildType(type, name), null, deps, null, null, null, null);
    }
}
