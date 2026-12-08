package com.github.igniteprchecker.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.Jackson2Defaults;
import com.github.igniteprchecker.config.GithubProperties;
import com.github.igniteprchecker.metrics.Metrics;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class GithubClientPersistenceTest {
    private final ObjectMapper mapper = Jackson2Defaults.mapper();

    private GithubClient client() {
        return new GithubClient(new GithubProperties("apache/ignite", null, 300), mapper, new Metrics(mapper));
    }

    @Test
    void restoresPrListFromSnapshotWithoutHittingGithub(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("github.json");
        // A fresh cacheTs means openPrs() serves the restored list and never calls the network.
        Files.writeString(file, "{\"prs\":[{\"number\":10,\"title\":\"Fix\",\"url\":\"https://github.com/apache/ignite/pull/10\"}],"
            + "\"cacheTs\":" + System.currentTimeMillis() + "}");

        GithubClient loaded = client();
        loaded.loadFrom(file);

        assertThat(loaded.openPrs()).containsExactly(new PrSummary(10, "Fix", "https://github.com/apache/ignite/pull/10", null, null, null));
    }

    @Test
    void switchingFromAPrivateForkDropsItsSavedTitles(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("github.json");
        Files.writeString(file, """
            {"prs":[{"number":10,"title":"Private","url":"https://github.com/private/ignite/pull/10"}],"cacheTs":1}
            """);
        GithubClient current = client();
        current.loadFrom(file);
        Path saved = dir.resolve("saved.json");
        current.saveTo(saved);

        assertThat(saved).doesNotExist();
    }

    @Test
    void saveThenLoadRoundTrips(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.json");
        Path b = dir.resolve("b.json");
        Files.writeString(a, "{\"prs\":[{\"number\":1,\"title\":\"T\",\"url\":\"https://github.com/apache/ignite/pull/1\"}],"
            + "\"cacheTs\":" + System.currentTimeMillis() + "}");

        GithubClient first = client();
        first.loadFrom(a);
        first.saveTo(b);

        GithubClient second = client();
        second.loadFrom(b);

        assertThat(second.openPrs()).containsExactly(new PrSummary(1, "T", "https://github.com/apache/ignite/pull/1", null, null, null));
    }

    @Test
    void saveWithEmptyCacheWritesNothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("github.json");

        client().saveTo(file); // cache is null (never loaded/fetched)

        assertThat(Files.exists(file)).isFalse();
    }
}
