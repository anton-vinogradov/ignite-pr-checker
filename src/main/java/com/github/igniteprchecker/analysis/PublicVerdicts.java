package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.analysis.model.BrokenSuite;
import com.github.igniteprchecker.analysis.model.TestVerdict;
import com.github.igniteprchecker.config.AnalysisProperties;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.config.TeamcityProperties;
import com.github.igniteprchecker.github.ThinClients;
import com.github.igniteprchecker.persist.SnapshotCache;
import com.github.igniteprchecker.persist.Snapshots;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The public part of finished runs. A GitHub comment can outlive the analysis cache. Keep its report by TeamCity
 * build number, including the project and tested PR commit so an old link can never open another run.
 */
@Component
public class PublicVerdicts implements SnapshotCache {
    static final int KEPT = 1_000;

    private static final String TC = "https://ci2.ignite.apache.org/";

    private final ObjectMapper mapper;
    private final MasterSuites masters;
    private final Set<String> projects = new HashSet<>();
    private final Map<Long, Report> reports = new LinkedHashMap<>();

    // MasterSuites reads AnalysisCache, which publishes here. Consult its local history only when a run finishes.
    public PublicVerdicts(ObjectMapper mapper, TeamcityProperties teamcity, GithubProperties github, ThinClients clients,
        AnalysisProperties analysis, @Lazy MasterSuites masters) {
        this.mapper = mapper;
        this.masters = masters;

        // A self-hosted checker can point its GitHub token, TeamCity URL or individual suites at private projects.
        if (!"apache/ignite".equals(github.repo()) || !"https://api.github.com".equals(github.apiUrl())
            || !"https://github.com".equals(github.webUrl()) || !TC.equals(teamcity.baseUrl().replaceAll("/+$", "") + "/"))
            return;

        if ("IgniteTests24Java8_RunAll".equals(analysis.runAllBuildType()))
            projects.add("ignite");
        ThinClients defaults = ThinClients.defaults();
        clients.all().stream().filter(c -> defaults.require(c.key()).equals(c)).forEach(c -> projects.add(c.key()));
    }

    public boolean supports(String project) {
        return projects.contains(project);
    }

    void ignite(AnalysisResult result) {
        remember("ignite", result.revision(), result.buildId(), result);
    }

    public void remember(String project, String sha, long build, AnalysisResult r) {
        if (!supports(project) || r.live() || r.finishedAt() <= 0 || r.prNumber() <= 0 || build <= 0)
            return;

        boolean same = "ignite".equals(project) && r.mergedAt() == 0 && !r.brokenSuites().isEmpty()
            && Caveats.onlyMasterFailures(r, masters);

        keep(new Report(project, r.prNumber(), build, revision(sha), r.computedAt(), r.finishedAt(),
            Caveats.standing(r, null), r.suitesRan(), r.suitesReused(), !r.otherCodeRuns().isEmpty(), r.interrupted(),
            same, r.incompleteSince() > 0, tests(r.blockers()), tests(r.watch()), tests(r.unverified()),
            r.brokenSuites().stream().map(s -> new Item(s.suiteName(), s.suiteBuildId(), null, cause(s))).toList(),
            r.shrunkSuites().stream().map(s -> new Item(s.suiteName(), s.suiteBuildId(), null,
                "ran " + s.tests() + " of master's " + s.baseline() + " tests")).toList(),
            r.cancelledSuites().stream().map(s -> new Item(s.suiteName(), s.suiteBuildId(), null, null)).toList(),
            tests(r.filtered()), TC));
    }

    private synchronized void keep(Report report) {
        if (!supports(report.project()) || !TC.equals(report.tcBase()))
            return;

        Report previous = reports.get(report.buildId());
        if (previous != null && (previous.computedAt() > report.computedAt()
            || !previous.incomplete() && report.incomplete()
            || !previous.matches(report.project(), report.pr(), null)
            || previous.revision() != null && !previous.revision().equalsIgnoreCase(report.revision())))
            return;

        reports.remove(report.buildId());
        reports.put(report.buildId(), report);
        if (reports.size() > KEPT)
            reports.remove(reports.keySet().iterator().next());
    }

    public synchronized Optional<Report> find(String project, int pr, Long build, String sha) {
        if (build != null)
            return Optional.ofNullable(reports.get(build)).filter(r -> r.matches(project, pr, sha));

        return reports.values().stream().filter(r -> r.matches(project, pr, sha))
            .max(Comparator.comparingLong(Report::buildId));
    }

    public static String revision(String sha) {
        return sha != null && sha.matches("[0-9a-fA-F]{40}") ? sha : null;
    }

    private static List<Item> tests(List<TestVerdict> tests) {
        return tests.stream().map(t -> new Item(t.suiteName(), t.suiteBuildId(),
            t.name() == null ? null : CauseClusters.AGENT_WORK_DIR.matcher(t.name()).replaceAll(""), null)).toList();
    }

    // TeamCity messages can contain checkout commands, paths and credentials. Only publish known categories.
    private static String cause(BrokenSuite s) {
        if (s.compileError())
            return "compilation error";
        if (s.artifactsUnavailable())
            return "artifacts unavailable";
        if (s.keptFromRunning())
            return "failed dependency";
        if (s.problems() != null) {
            for (String p : s.problems()) {
                if (p.startsWith("Failed to collect changes"))
                    return "failed to collect changes";
                if (p.equals("execution timeout") || p.equals("non-zero exit code") || p.equals("JVM crash"))
                    return p;
            }
        }
        return BrokenSuite.ran(s.tests(), s.baseline());
    }

    @Override public String fileName() {
        return "public-verdicts.json";
    }

    @Override public void saveTo(Path file) throws IOException {
        List<Report> copy;
        synchronized (this) {
            copy = List.copyOf(reports.values());
        }
        Snapshots.writeAtomic(mapper, file, copy);
    }

    @Override public void loadFrom(Path file) throws IOException {
        if (Files.exists(file)) {
            for (Report report : mapper.readValue(file.toFile(), Report[].class))
                keep(report);
        }
    }

    public record Item(String suiteName, long suiteBuildId, String name, String reason) {
    }

    public record Report(String project, int pr, long buildId, String revision, long computedAt, long finishedAt,
        Caveats.Standing standing, int suitesRan, int suitesReused, boolean mixed, boolean interrupted,
        boolean onlyMasterFailures, boolean incomplete, List<Item> blockers, List<Item> watch, List<Item> unverified,
        List<Item> brokenSuites, List<Item> shrunkSuites, List<Item> cancelledSuites, List<Item> filtered, String tcBase) {
        private boolean matches(String project, int pr, String sha) {
            return this.pr == pr && this.project.equals(project) && (sha == null || sha.equalsIgnoreCase(revision));
        }
    }
}
