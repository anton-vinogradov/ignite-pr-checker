package com.github.igniteprchecker.web;

import com.github.igniteprchecker.analysis.PublicVerdicts;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reads a saved report. A miss never starts an analysis or borrows a user's token. */
@RestController
public class PublicVerdictController {
    private final PublicVerdicts reports;

    public PublicVerdictController(PublicVerdicts reports) {
        this.reports = reports;
    }

    @GetMapping("/api/public/verdict")
    public ResponseEntity<PublicVerdicts.Report> verdict(@RequestParam String project, @RequestParam int pr,
        @RequestParam(required = false) String build, @RequestParam(required = false) String sha) {
        if (pr <= 0 || build != null && !build.matches("[1-9][0-9]{0,17}")
            || sha != null && (build == null || PublicVerdicts.revision(sha) == null))
            return ResponseEntity.badRequest().build();

        return ResponseEntity.of(reports.find(project, pr, build == null ? null : Long.valueOf(build), sha));
    }
}
