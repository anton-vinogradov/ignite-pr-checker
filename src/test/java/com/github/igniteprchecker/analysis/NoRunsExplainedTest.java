package com.github.igniteprchecker.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.analysis.model.PrTests;
import com.github.igniteprchecker.analysis.model.PrTests.AtRun;
import com.github.igniteprchecker.analysis.model.PrTests.SuiteCheck.State;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.dto.TcModel;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * PR 13335's SslRenewalTest and SslContextReloadTest had no runs in RunAll 9389046, and while a newer RunAll went the
 * page put that down to "an abstract base, or a class no suite runs": SecurityTestSuite held them, and they got these
 * names in commits pushed after that run. Whether a class is in a suite now comes from Ignite's own abandoned-tests
 * check of the PR's head; what the run's revision had of a class with no runs, from GitHub's comparison of that
 * revision with the head and from Ignite's check of that revision.
 */
class NoRunsExplainedTest {
    private static final String TOK = "tok";

    private static final int PR = 13335;

    private static final long CHAIN = 9389046L;

    private static final String BUILT = "5be1c0d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a7b8";

    private static final String HEAD = "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b";

    private static final long JOB = 51234567890L;

    private static final long BUILT_JOB = 51234500000L;

    private static final String RENEWAL =
        "modules/core/src/test/java/org/apache/ignite/internal/ssl/SslRenewalTest.java";

    private static final String RELOAD = "modules/core/src/test/java/org/apache/ignite/ssl/SslContextReloadTest.java";

    private static final String BASE = "modules/core/src/test/java/org/apache/ignite/ssl/AbstractSslReloadTest.java";

    private static final String BASIC = "modules/core/src/test/java/org/apache/ignite/ssl/GridSslBasicTest.java";

    private static final String SUITE = "modules/core/src/test/java/org/apache/ignite/testsuites/SecurityTestSuite.java";

    private final GithubClient github = mock(GithubClient.class);

    private final TcClient tc = mock(TcClient.class);

    private final PrTestRuns prTests = new PrTestRuns(github, tc,
        new AnalysisCache(new AnalysisProperties(null, "RunAll", null, null, null, null, null),
            Jackson2Defaults.mapper()));

    /** Commits 03b235d and 1f93640 renamed SslContextReloadNodeTest and moved SslRenewalTest after the run. */
    @Test
    void classesRenamedAfterTheRunWereNotThereUnderTheseNames() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "success");
        changes(Map.of(RENEWAL, "renamed", RELOAD, "renamed", SUITE, "modified"), false, true);

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.suiteCheck().state()).isEqualTo(State.PASSED);
        assertThat(answer.suiteCheck().sha()).isEqualTo(HEAD);
        assertThat(answer.classes()).extracting(c -> c.name().substring(c.name().lastIndexOf('.') + 1),
                PrTests.TestClass::notInSuite, PrTests.TestClass::atRun)
            .containsExactly(tuple("SslRenewalTest", false, AtRun.ABSENT), tuple("SslContextReloadTest", false,
                AtRun.ABSENT), tuple("AbstractSslReloadTest", false, AtRun.PASSED_CHECK),
                tuple("GridSslBasicTest", false, null));
    }

    /**
     * The classes were there at the run but in no suite, so Ignite's check of that revision failed naming them. A
     * commit after it put them in SecurityTestSuite, and changed SslRenewalTest on the way; the check of the head
     * passed. Neither the suite's change nor the class's says why there were no runs: the check of the run does.
     */
    @Test
    void classesPutInASuiteAfterTheRunWereInNoSuiteThen() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "failure", "org.apache.ignite.internal.ssl.SslRenewalTest",
            "org.apache.ignite.ssl.SslContextReloadTest");
        changes(Map.of(SUITE, "modified", RENEWAL, "modified"), false, true);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(AtRun.IN_NO_SUITE, AtRun.IN_NO_SUITE, AtRun.PASSED_CHECK, null);
    }

    /**
     * The PR added SslRenewalTest before the run, and a later commit only changed it: the run had it, under this name,
     * and Ignite's check of the run passed it.
     */
    @Test
    void aClassChangedAfterTheRunWasThereAtIt() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "success");
        changes(Map.of(RENEWAL, "modified"), false, true);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(AtRun.PASSED_CHECK, AtRun.PASSED_CHECK, AtRun.PASSED_CHECK, null);
    }

    /** A class nested in a class of the PR is named apart: the tag on the outer class would blame the wrong one. */
    @Test
    void aClassInNoSuiteIsMarkedAndTheOthersAreListed() {
        files();
        check(HEAD, JOB, "failure", "org.apache.ignite.ssl.SslContextReloadTest",
            "org.apache.ignite.internal.ssl.SslRenewalTest$ClientRenewal", "org.apache.ignite.ssl.SslSessionTest");
        when(tc.buildRevision(TOK, CHAIN)).thenReturn(Optional.of(HEAD));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.suiteCheck().state()).isEqualTo(State.FAILED);
        assertThat(answer.suiteCheck().elsewhere()).containsExactly(
            "org.apache.ignite.internal.ssl.SslRenewalTest$ClientRenewal", "org.apache.ignite.ssl.SslSessionTest");
        assertThat(answer.classes()).extracting(PrTests.TestClass::notInSuite, PrTests.TestClass::atRun)
            .containsExactly(tuple(false, AtRun.PASSED_CHECK), tuple(true, null), tuple(false, AtRun.PASSED_CHECK),
                tuple(false, null));
        verify(github, never()).changesBetween(anyString(), anyString());
    }

    /** Ignite's check still going says nothing of any class, and nothing more is asked to explain them. */
    @Test
    void whileTheCheckRunsNothingIsConcluded() {
        files();
        when(github.checkRuns(HEAD)).thenReturn(List.of(new GithubClient.CheckRun(JOB, "Check java code on JDK 17",
            "in_progress", null, null)));
        when(github.job(JOB)).thenReturn(new GithubClient.Job("in_progress", List.of(
            new GithubClient.Job.Step("Run abandoned tests checks.", "in_progress", null))));

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.suiteCheck().state()).isEqualTo(State.RUNNING);
        assertThat(answer.classes()).allSatisfy(c -> assertThat(c.atRun()).isNull());
        verify(tc, never()).buildRevision(anyString(), anyLong());
        verify(github, never()).changesBetween(anyString(), anyString());
    }

    /**
     * After a rebase GitHub's comparison holds master's changes too, and calls a file new that the run had: only
     * Ignite's check of the run tells.
     */
    @Test
    void aRewrittenBranchTellsOnlyByIgnitesCheckOfTheRun() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "failure", "org.apache.ignite.ssl.SslContextReloadTest");
        changes(Map.of(RENEWAL, "added"), true, true);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(null, AtRun.IN_NO_SUITE, null, null);
    }

    /** GitHub lists 300 files at most: a file not among them may still have changed. */
    @Test
    void aComparisonCutShortTellsOnlyOfTheFilesInIt() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "success");
        changes(Map.of(RENEWAL, "renamed"), false, false);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(AtRun.ABSENT, null, null, null);
    }

    /** The author pushed again before Ignite's job on the run's revision got to the step: it was cancelled. */
    @Test
    void withoutIgnitesCheckOfTheRunOnlyAClassNewSinceIsExplained() {
        files();
        check(HEAD, JOB, "success");
        check(BUILT, BUILT_JOB, "cancelled");
        changes(Map.of(RENEWAL, "renamed"), false, true);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(AtRun.ABSENT, null, null, null);
    }

    @Test
    void aClassNewSinceTheRunAsksNothingOfIgnitesCheckOfTheRun() {
        files();
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(RENEWAL, "added"),
            new GithubClient.PrFile(BASIC, "modified")));
        check(HEAD, JOB, "success");
        changes(Map.of(RENEWAL, "renamed"), false, true);

        assertThat(prTests.of(TOK, PR, CHAIN, false).classes()).extracting(PrTests.TestClass::atRun)
            .containsExactly(AtRun.ABSENT, null);
        verify(github, never()).checkRuns(BUILT);
    }

    @Test
    void aPrThatOnlyEditsATestSuiteStillReadsIgnitesCheck() {
        when(github.prTestFiles(PR)).thenReturn(List.of());
        when(github.prOutcome(PR)).thenReturn(new GithubClient.PrOutcome(false, false, 0, null, HEAD,
            "IGNITE-28867 Drop SSL test from suite"));
        check(HEAD, JOB, "failure", "org.apache.ignite.internal.ssl.SslRenewalTest");

        PrTests answer = prTests.of(TOK, PR, CHAIN, false);

        assertThat(answer.classes()).isEmpty();
        assertThat(answer.suiteCheck().state()).isEqualTo(State.FAILED);
        assertThat(answer.suiteCheck().elsewhere()).containsExactly("org.apache.ignite.internal.ssl.SslRenewalTest");
        assertThat(prTests.notInAnySuite(PR)).hasValueSatisfying(c -> assertThat(c.classes())
            .containsExactly("org.apache.ignite.internal.ssl.SslRenewalTest"));
        verify(tc, never()).testRunsOfClasses(anyString(), anyLong(), any());
    }

    @Test
    void theVerdictIsToldOfTheClassesInNoSuite() {
        files();
        check(HEAD, JOB, "failure", "org.apache.ignite.ssl.SslContextReloadTest");

        assertThat(prTests.notInAnySuite(PR)).hasValueSatisfying(c -> assertThat(c.classes())
            .containsExactly("org.apache.ignite.ssl.SslContextReloadTest"));
    }

    @Test
    void theVerdictIsToldNothingOfACheckThatPassed() {
        files();
        check(HEAD, JOB, "success");

        assertThat(prTests.notInAnySuite(PR)).isEmpty();
    }

    /** RunAll 9389046 ran GridSslBasicTest only. */
    private void files() {
        when(github.prTestFiles(PR)).thenReturn(List.of(new GithubClient.PrFile(RENEWAL, "added"),
            new GithubClient.PrFile(RELOAD, "added"), new GithubClient.PrFile(BASE, "modified"),
            new GithubClient.PrFile(BASIC, "modified")));
        when(github.prOutcome(PR)).thenReturn(new GithubClient.PrOutcome(false, false, 0, null, HEAD,
            "IGNITE-28867 SSL certificates reload"));
        when(tc.testRunsOfClasses(eq(TOK), eq(CHAIN), any())).thenReturn(Optional.of(List.of(
            new TcModel.TestOccurrence("build:(id:9389100),id:1", "SecurityTestSuite: org.apache.ignite.ssl."
                + "GridSslBasicTest.testBasic", "SUCCESS", new TcModel.TestRef(1L), new TcModel.BuildRef(9389100L,
                null, null, null, "IgniteTests24Java8_Security", new TcModel.BuildType("IgniteTests24Java8_Security",
                "Security"), null, null), null, 900L))));
    }

    /** The run's revision, and the files GitHub lists as changed between it and the head. */
    private void changes(Map<String, String> files, boolean rewritten, boolean complete) {
        when(tc.buildRevision(TOK, CHAIN)).thenReturn(Optional.of(BUILT));
        when(github.changesBetween(BUILT, HEAD)).thenReturn(new GithubClient.Changes(files, rewritten, complete));
    }

    /**
     * Ignite's job {@code job} on commit {@code sha}, its abandoned-tests step ended as {@code conclusion}, its log
     * naming the classes.
     */
    private void check(String sha, long job, String conclusion, String... notInSuite) {
        when(github.checkRuns(sha)).thenReturn(List.of(new GithubClient.CheckRun(job, "Check java code on JDK 17",
            "completed", conclusion, "https://github.com/apache/ignite/actions/runs/18001/job/" + job)));
        when(github.job(job)).thenReturn(new GithubClient.Job("completed", List.of(
            new GithubClient.Job.Step("Run abandoned tests checks.", "completed", conclusion))));
        String[] log = Stream.concat(Stream.of("[ERROR] List of non-suited classes (" + notInSuite.length + " items):"),
            Stream.of(notInSuite).map(c -> "[ERROR] \t" + c)).toArray(String[]::new);
        when(github.jobLog(eq(job), any())).thenAnswer(inv -> {
            Function<Stream<String>, ?> reader = inv.getArgument(1);

            return Optional.ofNullable(reader.apply(Stream.of(log)));
        });
    }
}
