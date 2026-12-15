/*
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */
package com.auto1.pantera;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.test.vertxmain.TestVertxMain;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HTTP/3 is not available: a repository whose configuration asks for it starts and is
 * served over HTTP/1.1, and a WARN ({@code event.action: http3_unavailable}) says so at
 * every start of it; HTTP client settings that ask for it are warned about too.
 *
 * @since 2.2.21
 */
final class VertxMainHttp3UnavailableTest {

    /**
     * Action of the warning.
     */
    private static final String ACTION = "http3_unavailable";

    /**
     * Warning about the HTTP client settings.
     */
    private static final String CLIENT =
        "HTTP/3 is not available in this version; outbound requests use HTTP/1.1 and HTTP/2";

    @TempDir
    private Path temp;

    @Test
    void repositoryAskingForHttp3StartsOverHttp1AndIsWarned() throws Exception {
        final int port = TestVertxMainBuilder.freePort();
        final int plain = TestVertxMainBuilder.freePort();
        final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
            .withUser("alice", "security/users/alice.yaml");
        this.repo(
            "h3-files",
            String.join(
                "\n",
                "  port: " + port,
                "  http3: true",
                "  http3_ssl:",
                "    jks:",
                "      path: " + this.temp.resolve("missing.jks"),
                "      password: secret",
                ""
            )
        );
        this.repo("plain-files", "  port: " + plain + "\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build()) {
            final HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
            final URI file = URI.create(
                String.format("http://127.0.0.1:%d/h3-files/a.txt", port)
            );
            final HttpResponse<String> put = client.send(
                VertxMainHttp3UnavailableTest.request(file)
                    .PUT(HttpRequest.BodyPublishers.ofString("over http/1.1"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            final HttpResponse<String> get = client.send(
                VertxMainHttp3UnavailableTest.request(file).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            MatcherAssert.assertThat(
                "the upload is stored", put.statusCode(), new IsEqual<>(201)
            );
            MatcherAssert.assertThat(
                "the download answers over HTTP/1.1",
                get.version(), new IsEqual<>(HttpClient.Version.HTTP_1_1)
            );
            MatcherAssert.assertThat(
                "the download serves the upload", get.body(), new IsEqual<>("over http/1.1")
            );
            MatcherAssert.assertThat(
                "one warning, for the repository that asks for HTTP/3 only",
                VertxMainHttp3UnavailableTest.warnings(capture),
                new IsEqual<>(
                    List.of(
                        "h3-files: HTTP/3 is not available in this version; repository"
                            + " h3-files is served over HTTP/1.1 and HTTP/2 only"
                    )
                )
            );
        }
    }

    @Test
    void everyStartOfTheRepositoryIsWarned() throws Exception {
        final RepoConfig cfg = this.config("  http3: true\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.warnHttp3("my-maven", cfg);
            VertxMain.warnHttp3("my-maven", cfg);
            MatcherAssert.assertThat(
                VertxMainHttp3UnavailableTest.warnings(capture),
                new IsEqual<>(
                    List.of(
                        "my-maven: HTTP/3 is not available in this version; repository"
                            + " my-maven is served over HTTP/1.1 and HTTP/2 only",
                        "my-maven: HTTP/3 is not available in this version; repository"
                            + " my-maven is served over HTTP/1.1 and HTTP/2 only"
                    )
                )
            );
        }
    }

    @Test
    void repositoryWithoutTheKeyIsNotWarned() throws Exception {
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.warnHttp3("no-key", this.config(""));
            VertxMain.warnHttp3("turned-off", this.config("  http3: false\n"));
            MatcherAssert.assertThat(
                VertxMainHttp3UnavailableTest.warnings(capture), new IsEqual<>(List.of())
            );
        }
    }

    @Test
    void repositoryHttpClientAskingForHttp3IsWarned() throws Exception {
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.warnHttp3(
                "my-proxy", this.config("  http_client:\n    http3: true\n")
            );
            VertxMain.warnHttp3(
                "other-proxy", this.config("  http_client:\n    trust_all: true\n")
            );
            MatcherAssert.assertThat(
                VertxMainHttp3UnavailableTest.warnings(capture),
                new IsEqual<>(List.of("my-proxy: " + VertxMainHttp3UnavailableTest.CLIENT))
            );
        }
    }

    @Test
    void httpClientSettingsAskingForHttp3AreWarned() throws Exception {
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.warnHttp3Client(
                HttpClientSettings.from(Yaml.createYamlInput("http3: true").readYamlMapping())
            );
            VertxMain.warnHttp3Client(
                HttpClientSettings.from(Yaml.createYamlInput("trust_all: true").readYamlMapping())
            );
            VertxMain.warnHttp3Client(new HttpClientSettings());
            MatcherAssert.assertThat(
                VertxMainHttp3UnavailableTest.warnings(capture),
                new IsEqual<>(List.of("null: " + VertxMainHttp3UnavailableTest.CLIENT))
            );
        }
    }

    /**
     * The warnings captured, as {@code <repository.name>: <message>}.
     * @param capture Capture
     * @return Warnings
     */
    private static List<String> warnings(final LogCapture capture) {
        return capture.action(VertxMainHttp3UnavailableTest.ACTION).stream()
            .map(
                (Map<String, Object> event) -> String.join(
                    ": ", String.valueOf(event.get("repository.name")),
                    String.valueOf(event.get("message"))
                )
            ).toList();
    }

    /**
     * A request with alice's credentials.
     * @param uri URI
     * @return Request builder
     */
    private static HttpRequest.Builder request(final URI uri) {
        return HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(30))
            .header(
                "Authorization",
                "Basic " + Base64.getEncoder().encodeToString(
                    "alice:123".getBytes(StandardCharsets.UTF_8)
                )
            );
    }

    /**
     * Write the configuration of a file repository the server loads at start.
     * @param name Repository name
     * @param extra More settings, as YAML lines
     * @throws Exception On error
     */
    private void repo(final String name, final String extra) throws Exception {
        Files.writeString(
            this.temp.resolve("repo").resolve(name + ".yml"),
            String.join(
                "",
                "repo:\n",
                "  type: file\n",
                "  storage:\n",
                "    type: fs\n",
                "    path: ", this.temp.resolve("data").toString(), "\n",
                extra
            )
        );
    }

    /**
     * Configuration of a file repository.
     * @param extra More settings, as YAML lines
     * @return Config
     * @throws Exception On error
     */
    private RepoConfig config(final String extra) throws Exception {
        return RepoConfig.from(
            Yaml.createYamlInput(
                String.join(
                    "",
                    "repo:\n",
                    "  type: file\n",
                    "  storage:\n",
                    "    type: fs\n",
                    "    path: ", this.temp.toString(), "\n",
                    extra
                )
            ).readYamlMapping(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo"),
            new StoragesCache(),
            false
        );
    }
}
