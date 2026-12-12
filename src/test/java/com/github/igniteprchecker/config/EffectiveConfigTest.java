package com.github.igniteprchecker.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.igniteprchecker.InstallScript;
import com.github.igniteprchecker.github.ThinClients;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * ANALYSIS_CONCURRENCY=0 quietly became 12 though application.yml says 8, and an unset cache TTL became 15 minutes
 * where the yml says 120. Nothing printed the settings in effect, so a typo in the env file went unnoticed, and a
 * fresh install with an empty APP_PUBLIC_URL or no SERVER_ADDRESS gave no sign of either.
 */
@ExtendWith(OutputCaptureExtension.class)
class EffectiveConfigTest {
    /** How install.sh's env file has it once the operator filled it in. */
    private static final Map<String, Object> INSTALLED = Map.of("SERVER_ADDRESS", "127.0.0.1",
        "APP_PUBLIC_URL", "https://prc.example.org", "SESSION_COOKIE_SECURE", "true",
        "SESSION_SECRET", "kq3v1n8Zp0", "GITHUB_TOKEN", "ghp_n0tReallyAToken");

    /** application.yml under the given environment variables, as Spring reads them; nothing from this machine. */
    private static ConfigurableEnvironment env(Map<String, Object> vars) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        MutablePropertySources sources = env.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new SystemEnvironmentPropertySource("vars", vars));
        new YamlPropertySourceLoader().load("application.yml",
            new FileSystemResource("src/main/resources/application.yml")).forEach(sources::addLast);
        ConfigurationPropertySources.attach(env);

        return env;
    }

    private static EffectiveConfig config(Map<String, Object> vars) throws IOException {
        ConfigurableEnvironment env = env(vars);
        Binder binder = Binder.get(env);

        return new EffectiveConfig(env, binder.bindOrCreate("teamcity", TeamcityProperties.class),
            binder.bindOrCreate("github", GithubProperties.class),
            binder.bindOrCreate("analysis", AnalysisProperties.class),
            binder.bindOrCreate("persist", PersistProperties.class),
            binder.bindOrCreate("warm", WarmProperties.class),
            binder.bindOrCreate("update", UpdateProperties.class),
            binder.bindOrCreate("admin", AdminProperties.class),
            binder.bindOrCreate("session", SessionProperties.class),
            new ThinClients(binder.bindOrCreate("python-client", PythonClientProperties.class),
                binder.bindOrCreate("thin-clients", ThinClientProperties.class)));
    }

    @Test
    void aNumberOutOfRangeIsReportedNotQuietlyReplaced() throws IOException {
        EffectiveConfig config = config(Map.of("SERVER_ADDRESS", "127.0.0.1", "ANALYSIS_CONCURRENCY", "0",
            "WARM_COUNT", "-5"));

        assertThat(config.settings()).containsEntry("ANALYSIS_CONCURRENCY", "8").containsEntry("WARM_COUNT", "50");
        assertThat(config.problems()).containsExactly("ANALYSIS_CONCURRENCY=0 is out of range; using 8",
            "WARM_COUNT=-5 is out of range; using 50");
    }

    @Test
    void theFallbacksAreTheDefaultsOfApplicationYml() throws IOException {
        Binder yml = Binder.get(env(Map.of()));

        assertThat(yml.bindOrCreate("analysis", AnalysisProperties.class))
            .isEqualTo(new AnalysisProperties(null, "IgniteTests24Java8_RunAll", null, null, null, null, null));
        assertThat(yml.bindOrCreate("warm", WarmProperties.class))
            .isEqualTo(new WarmProperties(null, null, null, null));
        assertThat(yml.bindOrCreate("persist", PersistProperties.class))
            .isEqualTo(new PersistProperties(null, null, null));
        assertThat(yml.bindOrCreate("github", GithubProperties.class))
            .isEqualTo(new GithubProperties(null, "", null));
        assertThat(yml.bindOrCreate("git-proxy", GitProxyProperties.class).enabled()).isFalse();
        assertThat(config(Map.of()).settings()).containsEntry("GIT_PROXY_ENABLED", "false");
    }

    /** Given the proxy flag in the env file, binding enables it and the settings report shows that value. */
    @Test
    void theProxyFlagIsBoundAndReported() throws IOException {
        Map<String, Object> vars = Map.of("GIT_PROXY_ENABLED", "true");

        assertThat(Binder.get(env(vars)).bindOrCreate("git-proxy", GitProxyProperties.class).enabled()).isTrue();
        assertThat(config(vars).settings()).containsEntry("GIT_PROXY_ENABLED", "true");
    }

    /**
     * A /run-all in a PR of the Python thin client runs one suite, which takes Ignite and the client from two VCS
     * roots. The repo, the suite and the roots are settings with defaults, listed with the rest.
     */
    @Test
    void thePythonClientsSettingsAreListedWithTheirDefaults() throws IOException {
        ConfigurableEnvironment env = env(Map.of("SERVER_ADDRESS", "127.0.0.1", "PYTHON_CLIENT_SUITE", "Py_Suite"));
        Binder binder = Binder.get(env);

        EffectiveConfig config = new EffectiveConfig(env, binder.bindOrCreate("teamcity", TeamcityProperties.class),
            binder.bindOrCreate("github", GithubProperties.class),
            binder.bindOrCreate("analysis", AnalysisProperties.class),
            binder.bindOrCreate("persist", PersistProperties.class),
            binder.bindOrCreate("warm", WarmProperties.class),
            binder.bindOrCreate("update", UpdateProperties.class),
            binder.bindOrCreate("admin", AdminProperties.class),
            binder.bindOrCreate("session", SessionProperties.class),
            new ThinClients(binder.bindOrCreate("python-client", PythonClientProperties.class),
                binder.bindOrCreate("thin-clients", ThinClientProperties.class)));

        assertThat(config.settings()).containsEntry("PYTHON_CLIENT_REPO", "apache/ignite-python-thin-client")
            .containsEntry("PYTHON_CLIENT_SUITE", "Py_Suite")
            .containsEntry("PYTHON_CLIENT_IGNITE_VCS_ROOT", "GitHubApacheIgnite")
            .containsEntry("PYTHON_CLIENT_VCS_ROOT", "GitHubApacheIgnitePythonThinClient");
        assertThat(Binder.get(env(Map.of())).bindOrCreate("python-client", PythonClientProperties.class))
            .isEqualTo(new PythonClientProperties(null, null, null, null));
    }

    /** Given configured PHP and Node.js suites, the effective settings show their values and default roots. */
    @Test
    void theOtherClientsSettingsUseTheirConfiguredValuesAndDefaults() throws IOException {
        EffectiveConfig config = config(Map.of("PHP_CLIENT_REPO", "example/php", "PHP_CLIENT_SUITE", "Php_Suite",
            "NODEJS_CLIENT_REPO", "example/node", "NODEJS_CLIENT_SUITE", "Node_Suite"));

        assertThat(config.settings()).containsEntry("PHP_CLIENT_REPO", "example/php")
            .containsEntry("PHP_CLIENT_SUITE", "Php_Suite")
            .containsEntry("PHP_CLIENT_IGNITE_VCS_ROOT", "GitHubApacheIgnite")
            .containsEntry("PHP_CLIENT_VCS_ROOT", "GitHubApacheIgnitePhpThinClient")
            .containsEntry("NODEJS_CLIENT_REPO", "example/node")
            .containsEntry("NODEJS_CLIENT_SUITE", "Node_Suite")
            .containsEntry("NODEJS_CLIENT_IGNITE_VCS_ROOT", "GitHubApacheIgnite")
            .containsEntry("NODEJS_CLIENT_VCS_ROOT", "GitHubApacheIgniteNodejsThinClient");
    }

    /** Given empty PHP and Node.js roots, the report names the defaults used by the registry. */
    @Test
    void emptyThinClientSettingsReportTheirEffectiveFallbacks() throws IOException {
        EffectiveConfig config = config(Map.of("PHP_CLIENT_VCS_ROOT", " ", "NODEJS_CLIENT_IGNITE_VCS_ROOT", ""));

        assertThat(config.problems()).contains("PHP_CLIENT_VCS_ROOT is empty; using GitHubApacheIgnitePhpThinClient",
            "NODEJS_CLIENT_IGNITE_VCS_ROOT is empty; using GitHubApacheIgnite");
    }

    @Test
    void aFreshInstallIsToldWhatItLeftOpen() throws IOException {
        EffectiveConfig config = config(Map.of("APP_PUBLIC_URL", ""));

        assertThat(config.settings()).containsEntry("SERVER_ADDRESS", "not set (all interfaces)")
            .containsEntry("APP_PUBLIC_URL", "empty");
        assertThat(config.problems()).containsExactly(
            "SERVER_ADDRESS is not set: port 8080 takes plain HTTP on every network interface — set it to 127.0.0.1"
                + " behind an HTTPS proxy, or to 0.0.0.0 if that is meant",
            "APP_PUBLIC_URL is empty: links this instance posts to PRs and JIRA lead nowhere — set it to the https"
                + " address users open");
        assertThat(config(INSTALLED).problems()).isEmpty();
    }

    /**
     * The env file install.sh wrote left port 8080 open on every interface, sent the session cookie over plain HTTP
     * and had no APP_PUBLIC_URL, so links pointed at someone else's instance; GITHUB_TOKEN was called an optional
     * read token though the checker posts with it.
     */
    @Test
    void aFreshInstallLeavesOnlyThePublicUrlToSet() throws IOException {
        String template = InstallScript.envTemplate();
        Map<String, Object> vars = new HashMap<>();
        for (String line : template.split("\n")) {
            int eq = line.indexOf('=');
            if (!line.startsWith("#") && eq > 0)
                vars.put(line.substring(0, eq), line.substring(eq + 1));
        }
        vars.put("SESSION_SECRET", "generated by install.sh");

        EffectiveConfig config = config(vars);

        assertThat(config.settings()).containsEntry("SERVER_ADDRESS", "127.0.0.1")
            .containsEntry("SESSION_COOKIE_SECURE", "true").containsEntry("APP_PUBLIC_URL", "empty");
        assertThat(config.problems()).singleElement().asString().startsWith("APP_PUBLIC_URL is empty");
        assertThat(template).contains("#GITHUB_TOKEN=").contains("every comment, edit and reaction")
            .contains("public_repo").contains("\nGIT_PROXY_ENABLED=false\n");
    }

    @Test
    void theStartupLineNamesEverySettingButNoSecret(CapturedOutput output) throws IOException {
        EffectiveConfig config = config(INSTALLED);

        config.report();

        assertThat(config.settings()).containsEntry("APP_PUBLIC_URL", "https://prc.example.org")
            .containsEntry("TC_BASE_URL", "https://ci2.ignite.apache.org/")
            .containsEntry("JIRA_BASE_URL", "https://issues.apache.org/jira")
            .containsEntry("MASTER_HISTORY_DEPTH", "100")
            .containsEntry("SESSION_COOKIE_SECURE", "true")
            .containsEntry("GITHUB_TOKEN", "set")
            .containsEntry("SESSION_SECRET", "set")
            .containsEntry("PRC_LOG_FILE", "not set (console only)");
        assertThat(output.getOut()).contains("effective config: SERVER_ADDRESS=127.0.0.1; SERVER_PORT=8080; ")
            .doesNotContain("ghp_n0tReallyAToken").doesNotContain("kq3v1n8Zp0");
    }

    /** The status page shows the settings to anyone signed in, and anyone may register on ci2. */
    @Test
    void aViewerWhoIsNotAnOperatorSeesHowManyOperatorsNotWho() throws IOException {
        Map<String, Object> vars = new HashMap<>(INSTALLED);
        vars.put("PRC_ADMINS", "avinogradov, NSamelchev");

        EffectiveConfig named = config(vars);

        assertThat(named.settings()).containsEntry("PRC_ADMINS", "avinogradov,nsamelchev");
        assertThat(named.settingsWithoutOperatorNames()).containsEntry("PRC_ADMINS", "2 names, shown to operators only")
            .containsEntry("APP_PUBLIC_URL", "https://prc.example.org").hasSameSizeAs(named.settings());
        assertThat(config(Map.of("PRC_ADMINS", "avinogradov")).settingsWithoutOperatorNames())
            .containsEntry("PRC_ADMINS", "1 name, shown to operators only");
        assertThat(config(INSTALLED).settingsWithoutOperatorNames()).containsEntry("PRC_ADMINS", "none");
    }

    @Test
    void anEmptyRepoIsReportedWithWhatIsUsedInstead(CapturedOutput output) throws IOException {
        EffectiveConfig config = config(Map.of("SERVER_ADDRESS", "127.0.0.1", "GITHUB_REPO", " "));

        config.report();

        assertThat(config.problems()).containsExactly("GITHUB_REPO is empty; using apache/ignite");
        assertThat(output.getOut()).contains("WARN").contains("config: GITHUB_REPO is empty; using apache/ignite");
    }

    /** Link GitHub needs the OAuth App's client ID, which GitHub shows anyone, and its secret, which the log must not. */
    @Test
    void theOAuthAppShowsItsClientIdAndHidesItsSecret(CapturedOutput output) throws IOException {
        Map<String, Object> vars = new HashMap<>(INSTALLED);
        vars.putAll(Map.of("GITHUB_OAUTH_CLIENT_ID", "Iv1.0123abcd", "GITHUB_OAUTH_CLIENT_SECRET", "s3cr3tOfTheApp"));
        EffectiveConfig config = config(vars);

        config.report();

        assertThat(config.settings()).containsEntry("GITHUB_OAUTH_CLIENT_ID", "Iv1.0123abcd")
            .containsEntry("GITHUB_OAUTH_CLIENT_SECRET", "set");
        assertThat(config.problems()).isEmpty();
        assertThat(output.getOut()).doesNotContain("s3cr3tOfTheApp");
        assertThat(config(INSTALLED).settings()).containsEntry("GITHUB_OAUTH_CLIENT_ID", "not set")
            .containsEntry("GITHUB_OAUTH_CLIENT_SECRET", "not set");
    }

    /** One of the two set: the operator meant to have Link GitHub, and it is off. */
    @Test
    void halfAnOAuthAppIsAProblem() throws IOException {
        Map<String, Object> vars = new HashMap<>(INSTALLED);
        vars.put("GITHUB_OAUTH_CLIENT_ID", "Iv1.0123abcd");

        assertThat(config(vars).problems()).containsExactly("GITHUB_OAUTH_CLIENT_SECRET is not set: users cannot link"
            + " their GitHub accounts with Link GitHub — set both, or neither");
    }

    /** GitHub sends a user back from Link GitHub to the public address: without it the button is gone. */
    @Test
    void anOAuthAppWithoutThePublicUrlIsSaidToBeOff() throws IOException {
        Map<String, Object> vars = new HashMap<>(INSTALLED);
        vars.putAll(Map.of("GITHUB_OAUTH_CLIENT_ID", "Iv1.0123abcd", "GITHUB_OAUTH_CLIENT_SECRET", "s3cr3tOfTheApp",
            "APP_PUBLIC_URL", ""));

        assertThat(config(vars).problems()).containsExactly("APP_PUBLIC_URL is empty: links this instance posts to PRs"
            + " and JIRA lead nowhere, and Link GitHub is off — set it to the https address users open");
    }

    /**
     * Adding PRs' tests to suites picks the suite by a rule, with no model. An env file written for the release that
     * asked Claude still sets the Anthropic key and model: nothing reads them, and they are no config problem.
     */
    @Test
    void theAnthropicSettingsOfAnOlderEnvFileAreNotRead() throws IOException {
        Map<String, Object> vars = new HashMap<>(INSTALLED);
        vars.putAll(Map.of("ANTHROPIC_API_KEY", "sk-ant-n0tReallyAKey", "PRC_AI_MODEL", " ", "AI_READ_TIMEOUT", "300s"));
        EffectiveConfig config = config(vars);

        assertThat(config.settings()).doesNotContainKeys("ANTHROPIC_API_KEY", "PRC_AI_MODEL", "AI_READ_TIMEOUT");
        assertThat(config.problems()).isEmpty();
        assertThat(config.line()).doesNotContain("sk-ant-n0tReallyAKey");
    }

    @Test
    void surroundingWhitespaceOnGithubTokenIsStripped() throws IOException {
        GithubProperties padded = Binder.get(env(Map.of("GITHUB_TOKEN", "  ghp_n0tReallyAToken \n")))
            .bindOrCreate("github", GithubProperties.class);
        GithubProperties blank = Binder.get(env(Map.of("GITHUB_TOKEN", "   ")))
            .bindOrCreate("github", GithubProperties.class);

        assertThat(padded.token()).isEqualTo("ghp_n0tReallyAToken");
        assertThat(blank.token()).isNull();
    }
}
