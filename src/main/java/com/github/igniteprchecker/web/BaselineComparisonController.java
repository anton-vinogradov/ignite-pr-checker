package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.BlockerAnalyzer;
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
    private final Semaphore comparison = new Semaphore(1);

    public BaselineComparisonController(PublicVerdicts reports, TcClient tc, BlockerAnalyzer analyzer) {
        this.reports = reports;
        this.tc = tc;
        this.analyzer = analyzer;
    }

    @GetMapping("/api/verdict/baseline")
    public ResponseEntity<Offer> baseline(@RequestParam String project, @RequestParam int pr, @RequestParam long build,
        @RequestParam String sha, @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token) {
        Report source = source(project, pr, build, sha);
        if (source == null)
            return ResponseEntity.notFound().build();

        Optional<BaseRun> newer = tc.latestFinishedBaseRun(token, source.targetBranch(), 0)
            .filter(run -> run.finishedAt() > source.finishedAt() && run.id() != source.baselineBuildId());
        return ResponseEntity.ok(new Offer(source.targetBranch(), source.computedAt(),
            source.baselineBuildId() > 0 ? source.baselineBuildId() : null, newer.map(BaseRun::id).orElse(null)));
    }

    @PostMapping("/api/verdict/compare")
    public ResponseEntity<?> compare(@RequestParam String project, @RequestParam int pr, @RequestParam long build,
        @RequestParam String sha, @RequestParam long baseBuild, @RequestParam long sourceAt,
        @RequestAttribute(AuthInterceptor.TOKEN_ATTR) String token) {
        Report source = source(project, pr, build, sha);
        if (source == null)
            return ResponseEntity.notFound().build();
        if (source.computedAt() != sourceAt)
            return ResponseEntity.status(409).body(Map.of("reason", "source_changed"));
        if (baseBuild <= 0 || baseBuild == source.baselineBuildId())
            return ResponseEntity.badRequest().build();

        if (!comparison.tryAcquire())
            return ResponseEntity.status(429).build();
        try {
            Optional<BaseRun> selected = tc.finishedBaseRun(token, source.targetBranch(), baseBuild)
                .filter(run -> run.finishedAt() > source.finishedAt());
            if (selected.isEmpty())
                return ResponseEntity.status(409).body(Map.of("reason", "baseline_unavailable"));

            Optional<AnalysisResult> compared = analyzer.compareBaseline(token, source, selected.get(),
                original -> source.sameVerdict(reports.report(project, source.revision(), build, original)));
            if (compared.isEmpty())
                return ResponseEntity.status(409).body(Map.of("reason", "evidence_unavailable"));

            return ResponseEntity.ok(reports.report(project, source.revision(), build, compared.get()));
        }
        finally {
            comparison.release();
        }
    }

    private Report source(String project, int pr, long build, String sha) {
        if (!"ignite".equals(project) || !reports.supports(project) || pr <= 0 || build <= 0
            || PublicVerdicts.revision(sha) == null)
            return null;
        return reports.find(project, pr, build, sha)
            .filter(r -> r.targetBranch() != null && !r.targetBranch().isBlank() && r.finishedAt() > 0
                && r.computedAt() / 1000 >= r.finishedAt()).orElse(null);
    }

    public record Offer(String targetBranch, long sourceAt, Long originalBuildId, Long newerBuildId) {
    }
}
