package com.github.igniteprchecker.analysis;

import com.github.igniteprchecker.github.GithubClient;
import com.github.igniteprchecker.github.GithubClient.SourceChanges;
import com.puppycrawl.tools.checkstyle.JavaParser;
import com.puppycrawl.tools.checkstyle.api.CheckstyleException;
import com.puppycrawl.tools.checkstyle.api.DetailAST;
import com.puppycrawl.tools.checkstyle.api.FileText;
import com.puppycrawl.tools.checkstyle.api.FullIdent;
import com.puppycrawl.tools.checkstyle.api.TokenTypes;
import com.puppycrawl.tools.checkstyle.utils.AnnotationUtil;
import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Checks whether every missing test belongs to a method added to the target after the branches diverged. */
final class TargetTestSources {
    private static final Logger log = LoggerFactory.getLogger(TargetTestSources.class);

    private static final Pattern NAME = Pattern.compile(
        "(?:[\\w$.]+: )?(org\\.apache\\.ignite\\.[\\w.]+)\\.([A-Za-z_]\\w*)(?:\\[.*])?");

    private static final Set<String> JUNIT = Set.of("org.junit.Test", "org.junit.jupiter.api.Test");

    // A changed class needs the common ancestor, the PR and the target. Bound both GitHub calls and parser input.
    private static final int MAX_CLASSES = 3;
    private static final int MAX_BYTES = 400_000;

    private final GithubClient github;

    TargetTestSources(GithubClient github) {
        this.github = github;
    }

    boolean explains(String prRevision, String targetRevision, List<String> missingNames) {
        if (PublicVerdicts.revision(prRevision) == null || PublicVerdicts.revision(targetRevision) == null
            || prRevision.equals(targetRevision) || missingNames.isEmpty())
            return false;

        Map<String, Set<String>> methods = new HashMap<>();
        for (String name : missingNames) {
            if (name == null)
                return false;
            Matcher match = NAME.matcher(name);
            if (!match.matches())
                return false;
            methods.computeIfAbsent(match.group(1), k -> new HashSet<>()).add(match.group(2));
            if (methods.size() > MAX_CLASSES)
                return false;
        }

        try {
            SourceChanges target = github.sourceChanges(prRevision, targetRevision);
            String base = target.mergeBase();
            if (PublicVerdicts.revision(base) == null || base.equals(targetRevision))
                return false;

            SourceChanges pr = null;
            for (var entry : methods.entrySet()) {
                String type = entry.getKey();
                String suffix = "/src/test/java/" + type.replace('.', '/') + ".java";
                List<String> paths = target.files().keySet().stream().filter(p -> p.endsWith(suffix)).toList();
                if (paths.size() != 1)
                    return false;

                String path = paths.get(0);
                String status = target.files().get(path);
                if ("modified".equals(status)) {
                    String old = source(base, path);
                    if (!prRevision.equals(base) && !old.equals(source(prRevision, path)))
                        return false;
                    if (!Collections.disjoint(methodsOf(old, type, false), entry.getValue()))
                        return false;
                }
                else if ("added".equals(status)) {
                    // A truncated list could hide a matching file removed from another module.
                    if (!target.complete())
                        return false;
                    // A missing file and a failed lookup can both return 404. Require a complete PR comparison.
                    if (!prRevision.equals(base)) {
                        if (pr == null)
                            pr = github.sourceChanges(base, prRevision);
                        if (!pr.complete() || !base.equals(pr.mergeBase())
                            || pr.files().keySet().stream().anyMatch(p -> p.endsWith(suffix)))
                            return false;
                    }
                }
                else
                    return false;

                if (!methodsOf(source(targetRevision, path), type, true).containsAll(entry.getValue()))
                    return false;
            }

            return true;
        }
        catch (RuntimeException | CheckstyleException e) {
            log.info("Could not verify additional target tests for {} against {}. Keeping the suite warning. {}",
                prRevision, targetRevision, e.getClass().getSimpleName());
            return false;
        }
    }

    private String source(String revision, String path) {
        return github.rawFileUpTo(github.repo(), revision, path, MAX_BYTES).orElseThrow();
    }

    /** Only declarations on the named top-level class count. A nested class can reuse the same method names. */
    private static Set<String> methodsOf(String source, String type, boolean onlyTests) throws CheckstyleException {
        FileText text = new FileText(new File(type + ".java"), source.lines().toList());
        DetailAST root = JavaParser.parseFileText(text, JavaParser.Options.WITHOUT_COMMENTS);
        String pkg = null;
        boolean importsTest = false;
        for (DetailAST node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getType() == TokenTypes.PACKAGE_DEF)
                pkg = FullIdent.createFullIdent(node.findFirstToken(TokenTypes.DOT)).getText();
            if (node.getType() == TokenTypes.IMPORT)
                importsTest |= JUNIT.contains(FullIdent.createFullIdent(node.findFirstToken(TokenTypes.DOT)).getText());
            if (node.getType() != TokenTypes.CLASS_DEF
                || !type.equals(pkg + "." + node.findFirstToken(TokenTypes.IDENT).getText()))
                continue;

            Set<String> names = new HashSet<>();
            DetailAST body = node.findFirstToken(TokenTypes.OBJBLOCK);
            for (DetailAST m = body.getFirstChild(); m != null; m = m.getNextSibling()) {
                if (m.getType() == TokenTypes.METHOD_DEF && (!onlyTests || newTestCandidate(m, importsTest)))
                    names.add(m.findFirstToken(TokenTypes.IDENT).getText());
            }

            return names;
        }

        throw new IllegalArgumentException("Expected test class missing from source");
    }

    private static boolean newTestCandidate(DetailAST method, boolean importsTest) {
        // An override can replace an inherited test that already ran under the same name.
        if (AnnotationUtil.containsAnnotation(method, "Override")
            || AnnotationUtil.containsAnnotation(method, "java.lang.Override"))
            return false;

        return AnnotationUtil.containsAnnotation(method, JUNIT)
            || importsTest && AnnotationUtil.containsAnnotation(method, "Test");
    }
}
