package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.BlockerAnalyzer;
import com.github.igniteprchecker.analysis.MasterSuites;
import com.github.igniteprchecker.analysis.PendingCommits;
import com.github.igniteprchecker.analysis.PublicVerdicts;
import com.github.igniteprchecker.analysis.PublicVerdicts.Report;
import com.github.igniteprchecker.analysis.model.AnalysisResult;
import com.github.igniteprchecker.tc.TcClient;
import com.github.igniteprchecker.tc.TcClient.BaseRun;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BaselineComparisonController {
    private final PublicVerdicts reports;
    private final TcClient tc;
    private final BlockerAnalyzer analyzer;
    private final PendingCommits pending;
    private final MasterSuites masters;
    private final Semaphore comparison = new Semaphore(1);

    public BaselineComparisonController(PublicVerdicts reports, TcClient tc, BlockerAnalyzer analyzer,
        PendingCommits pending, MasterSuites masters) {
        this.pending = pending;
        this.masters = masters;
        this.reports = reports;
        this.tc = tc;
        this.analyzer = analyzer;
    }

    @GetMapping("/api/verdict/baseline")
    public ResponseEntity<Offer> baseline(@RequestParam String project, @RequestParam int pr, @RequestParam long build,
        @RequestParam String sha, @RequestParam String targetBranch, @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token) {
        Report source = source(project, pr, build, sha, targetBranch);
        if (source == null || !analyzer.openOnTarget(source))
            return ResponseEntity.notFound().build();

        return ResponseEntity.ok(new Offer(targetBranch, source.baselineBuildId() > 0 ? source.baselineBuildId() : null,
            newer(token, source).map(BaseRun::id).orElse(null)));
    }

    @PostMapping("/api/verdict/compare")
    public ResponseEntity<?> compare(@RequestParam String project, @RequestParam int pr, @RequestParam long build,
        @RequestParam String sha, @RequestParam String targetBranch, @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token) {
        if (!comparison.tryAcquire())
            return ResponseEntity.status(429).build();
        try {
            Report source = source(project, pr, build, sha, targetBranch);
            if (source == null || !analyzer.openOnTarget(source))
                return ResponseEntity.status(409).body(Map.of("reason", "source_changed"));

            Optional<BaseRun> latest = newer(token, source);
            if (latest.isEmpty())
                return ResponseEntity.status(409).body(Map.of("reason", "baseline_unavailable"));

            Optional<AnalysisResult> result = analyzer.updateBaseline(token, source, latest.get());
            if (result.isEmpty())
                return ResponseEntity.status(409).body(Map.of("reason", "evidence_unavailable"));

            return ResponseEntity.ok(AnalyzeController.Served.of(result.get(), analyzer, pending, masters));
        }
        finally {
            comparison.release();
        }
    }

    private Optional<BaseRun> newer(String token, Report source) {
        long cutoff = Math.max(source.finishedAt(), source.baselineAt());
        return tc.latestFinishedBaseRun(token, source.targetBranch(), 0)
            .filter(run -> run.id() != source.baselineBuildId() && (run.finishedAt() > cutoff
                || run.finishedAt() == cutoff && cutoff > source.finishedAt() && run.id() > source.baselineBuildId()));
    }

    private Report source(String project, int pr, long build, String sha, String targetBranch) {
        if (!"ignite".equals(project) || pr <= 0 || build <= 0 || PublicVerdicts.revision(sha) == null
            || targetBranch.isBlank())
            return null;
        return reports.find(project, pr, null, null)
            .filter(r -> r.buildId() == build && r.liveBuildId() == null && sha.equalsIgnoreCase(r.revision())
                && targetBranch.equals(r.targetBranch()) && r.finishedAt() > 0).orElse(null);
    }

    public record Offer(String targetBranch, Long originalBuildId, Long newerBuildId) {
    }
}
