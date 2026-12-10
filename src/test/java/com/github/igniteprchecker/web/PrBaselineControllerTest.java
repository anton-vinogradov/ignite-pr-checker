package com.github.igniteprchecker.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcResponseException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

class PrBaselineControllerTest {
    private static final String RELEASE = "ignite-2.19";
    private static final int PR = 13930;

    private final PrTitleController titles = mock(PrTitleController.class);
    private final TcClient tc = mock(TcClient.class);
    private final AtomicLong now = new AtomicLong();
    private final PrBaselineController page = new PrBaselineController(titles, tc, now::get);

    @Test
    void theFirstRunMovesFromMissingToRunningToAUsableComparison() {
        when(titles.openTarget(PR)).thenReturn(Optional.of(RELEASE));
        when(tc.baselineHistory("t", RELEASE, 5))
            .thenReturn(new TcClient.BaselineHistory(0, new TcClient.PendingBaseline(false, "configuration")))
            .thenReturn(new TcClient.BaselineHistory(0, new TcClient.PendingBaseline(true, "build")))
            .thenReturn(new TcClient.BaselineHistory(1, null));
        assertThat(page.baseline(PR, "t")).isEqualTo(new PrBaselineController.Status("missing", RELEASE, 0, 5, "configuration"));
        now.addAndGet(PrBaselineController.KEEP_MS);
        assertThat(page.baseline(PR, "t")).isEqualTo(new PrBaselineController.Status("running", RELEASE, 0, 5, "build"));
        now.addAndGet(PrBaselineController.KEEP_MS);
        assertThat(page.baseline(PR, "t")).isEqualTo(new PrBaselineController.Status("ready", RELEASE, 1, 5, null));
    }

    @Test
    void theSameTargetSharesAReadOnlyWithTheSameCredentials() {
        when(titles.openTarget(PR)).thenReturn(Optional.of(RELEASE));
        when(titles.openTarget(PR + 1)).thenReturn(Optional.of(RELEASE));
        when(tc.baselineHistory("t", RELEASE, 5)).thenReturn(new TcClient.BaselineHistory(3, null));
        when(tc.baselineHistory("other", RELEASE, 5)).thenThrow(new IllegalStateException("read failed"));
        assertThat(page.baseline(PR, "t").completedRuns()).isEqualTo(3);
        assertThat(page.baseline(PR + 1, "t").completedRuns()).isEqualTo(3);
        verify(tc).baselineHistory("t", RELEASE, 5);
        assertThat(page.baseline(PR + 1, "other")).isEqualTo(new PrBaselineController.Status("unknown", RELEASE, null, 5, null));
    }

    @Test
    void aTargetChangeChecksTheNewBranchImmediately() {
        when(titles.openTarget(PR)).thenReturn(Optional.of("master"), Optional.of(RELEASE));
        when(tc.baselineHistory("t", "master", 5)).thenReturn(new TcClient.BaselineHistory(5, null));
        when(tc.baselineHistory("t", RELEASE, 5)).thenReturn(new TcClient.BaselineHistory(2, null));
        assertThat(page.baseline(PR, "t").completedRuns()).isEqualTo(5);
        assertThat(page.baseline(PR, "t")).isEqualTo(new PrBaselineController.Status("ready", RELEASE, 2, 5, null));
    }

    @Test
    void anUnknownTargetCannotReportZeroRuns() {
        assertThat(page.baseline(PR, "t")).isEqualTo(new PrBaselineController.Status("unknown", null, null, 5, null));
        verifyNoInteractions(tc);
    }

    @Test
    void thePageLetsTheSessionGuardCheckARejectedToken() {
        when(titles.openTarget(PR)).thenReturn(Optional.of(RELEASE));
        var rejected = new TcResponseException(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED,
            "Unauthorized", null, null, null));
        when(tc.baselineHistory("t", RELEASE, 5)).thenThrow(rejected);
        assertThatThrownBy(() -> page.baseline(PR, "t")).isSameAs(rejected);
    }
}
