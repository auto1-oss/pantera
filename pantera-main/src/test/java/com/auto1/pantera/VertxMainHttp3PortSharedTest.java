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

import com.auto1.pantera.api.RepositoryEvents;
import com.auto1.pantera.test.vertxmain.TestVertxMain;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A repository asking for HTTP/3 never takes a port that something else also
 * claims: up to 2.2.20 its port was UDP and could share its number with a TCP
 * listener. It is not started, a {@code repo_start} failure with
 * {@code event.reason: http3_port_shared} names the other user, and
 * everything else starts and serves.
 *
 * @since 2.2.21
 */
final class VertxMainHttp3PortSharedTest {

    /**
     * Reason of the failure.
     */
    private static final String REASON = "http3_port_shared";

    /**
     * Upload served back by a repository.
     */
    private static final String BODY = "over http/1.1";

    @TempDir
    private Path temp;

    /**
     * Client.
     */
    private HttpClient client;

    @BeforeEach
    void setUp() {
        this.client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    @Test
    void repositoryOnTheMainPortIsNotStarted() throws Exception {
        final int main = VertxMainHttp3PortSharedTest.freePort();
        final int api = VertxMainHttp3PortSharedTest.freePort();
        final TestVertxMainBuilder builder = this.builder();
        this.repo("h3-main", "  port: " + main + "\n  http3: true\n");
        this.repo("plain-files", "");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build(main, api)) {
            MatcherAssert.assertThat(
                "the main port serves the repositories that have no port of their own",
                this.roundTrip(main, "plain-files"), new IsEqual<>(VertxMainHttp3PortSharedTest.BODY)
            );
            MatcherAssert.assertThat(
                "the API starts", this.health(api), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "the repository asking for HTTP/3 is not started, naming the main port",
                VertxMainHttp3PortSharedTest.failures(capture),
                new IsEqual<>(
                    List.of(VertxMainHttp3PortSharedTest.failure("h3-main", main, "the main port"))
                )
            );
            MatcherAssert.assertThat(
                "the repository is not reported as started",
                VertxMainHttp3PortSharedTest.started(capture, "h3-main"), new IsEqual<>(0)
            );
        }
    }

    @Test
    void repositoryOnTheApiPortIsNotStarted() throws Exception {
        final int main = VertxMainHttp3PortSharedTest.freePort();
        final int api = VertxMainHttp3PortSharedTest.freePort();
        final int plain = VertxMainHttp3PortSharedTest.freePort();
        final TestVertxMainBuilder builder = this.builder();
        this.repo("h3-api", "  port: " + api + "\n  http3: true\n");
        this.repo("plain-files", "  port: " + plain + "\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build(main, api)) {
            MatcherAssert.assertThat(
                "the API binds its port and answers", this.health(api), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "the other repository starts and serves",
                this.roundTrip(plain, "plain-files"), new IsEqual<>(VertxMainHttp3PortSharedTest.BODY)
            );
            MatcherAssert.assertThat(
                "the repository asking for HTTP/3 is not started, naming the API port",
                VertxMainHttp3PortSharedTest.failures(capture),
                new IsEqual<>(
                    List.of(VertxMainHttp3PortSharedTest.failure("h3-api", api, "the API port"))
                )
            );
        }
    }

    @Test
    void repositoryOnThePortOfAnotherRepositoryIsNotStarted() throws Exception {
        final int main = VertxMainHttp3PortSharedTest.freePort();
        final int shared = VertxMainHttp3PortSharedTest.freePort();
        final TestVertxMainBuilder builder = this.builder();
        this.repo("a-h3", "  port: " + shared + "\n  http3: true\n");
        this.repo("b-plain", "  port: " + shared + "\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build(main, VertxMainHttp3PortSharedTest.freePort())) {
            MatcherAssert.assertThat(
                "the port serves the repository that does not ask for HTTP/3",
                this.roundTrip(shared, "b-plain"), new IsEqual<>(VertxMainHttp3PortSharedTest.BODY)
            );
            MatcherAssert.assertThat(
                "the repository asking for HTTP/3 is not started, naming the other one",
                VertxMainHttp3PortSharedTest.failures(capture),
                new IsEqual<>(
                    List.of(VertxMainHttp3PortSharedTest.failure("a-h3", shared, "repository b-plain"))
                )
            );
            MatcherAssert.assertThat(
                "the other repository is reported as started",
                VertxMainHttp3PortSharedTest.started(capture, "b-plain"), new IsEqual<>(1)
            );
        }
    }

    @Test
    void twoRepositoriesAskingForHttp3OnOnePortAreNotStarted() throws Exception {
        final int main = VertxMainHttp3PortSharedTest.freePort();
        final int api = VertxMainHttp3PortSharedTest.freePort();
        final int shared = VertxMainHttp3PortSharedTest.freePort();
        final int plain = VertxMainHttp3PortSharedTest.freePort();
        final TestVertxMainBuilder builder = this.builder();
        this.repo("h3-one", "  port: " + shared + "\n  http3: true\n");
        this.repo("h3-two", "  port: " + shared + "\n  http3: true\n");
        this.repo("plain-files", "  port: " + plain + "\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build(main, api)) {
            MatcherAssert.assertThat(
                "the other repository starts and serves",
                this.roundTrip(plain, "plain-files"), new IsEqual<>(VertxMainHttp3PortSharedTest.BODY)
            );
            MatcherAssert.assertThat(
                "the API starts", this.health(api), new IsEqual<>(200)
            );
            Assertions.assertThrows(
                ConnectException.class,
                () -> this.client.send(
                    VertxMainHttp3PortSharedTest.request(
                        URI.create(String.format("http://127.0.0.1:%d/h3-one/a.txt", shared))
                    ).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                ),
                "nothing listens on the shared port"
            );
            MatcherAssert.assertThat(
                "neither repository is started, each naming the other",
                VertxMainHttp3PortSharedTest.failures(capture).stream().sorted().toList(),
                new IsEqual<>(
                    List.of(
                        VertxMainHttp3PortSharedTest.failure("h3-one", shared, "repository h3-two"),
                        VertxMainHttp3PortSharedTest.failure("h3-two", shared, "repository h3-one")
                    )
                )
            );
        }
    }

    @Test
    void repositoryAddedAtRuntimeOnATakenPortIsNotReportedAsStarted() throws Exception {
        final int main = VertxMainHttp3PortSharedTest.freePort();
        final int shared = VertxMainHttp3PortSharedTest.freePort();
        final TestVertxMainBuilder builder = this.builder();
        this.repo("plain-files", "  port: " + shared + "\n");
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = builder.build(main, VertxMainHttp3PortSharedTest.freePort())) {
            this.repo("h3-late", "  port: " + shared + "\n  http3: true\n");
            server.server().eventBus().publish(
                RepositoryEvents.ADDRESS, RepositoryEvents.upsert("h3-late")
            );
            final long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (VertxMainHttp3PortSharedTest.failures(capture).isEmpty()
                && System.nanoTime() < deadline) {
                Thread.sleep(50L);
            }
            MatcherAssert.assertThat(
                "the repository added at runtime is not started, naming the other one",
                VertxMainHttp3PortSharedTest.failures(capture),
                new IsEqual<>(
                    List.of(
                        VertxMainHttp3PortSharedTest.failure("h3-late", shared, "repository plain-files")
                    )
                )
            );
            MatcherAssert.assertThat(
                "the port still serves the repository that had it",
                this.roundTrip(shared, "plain-files"), new IsEqual<>(VertxMainHttp3PortSharedTest.BODY)
            );
            MatcherAssert.assertThat(
                "the repository added at runtime is not reported as started",
                VertxMainHttp3PortSharedTest.started(capture, "h3-late"), new IsEqual<>(0)
            );
        }
    }

    /**
     * A port nothing listens on, not even on the loopback address alone: a
     * port taken on the wildcard address with address reuse can be one that
     * another program listens on at {@code 127.0.0.1}, which then answers
     * the requests of the test.
     * @return Port
     * @throws IOException On error
     */
    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            return socket.getLocalPort();
        }
    }

    /**
     * Builder of a server with alice.
     * @return Builder
     * @throws IOException On error
     */
    private TestVertxMainBuilder builder() throws IOException {
        return new TestVertxMainBuilder(this.temp).withUser("alice", "security/users/alice.yaml");
    }

    /**
     * Upload a file to a repository and download it.
     * @param port Port
     * @param repo Repository
     * @return Body of the download
     * @throws Exception On error
     */
    private String roundTrip(final int port, final String repo) throws Exception {
        final URI file = URI.create(String.format("http://127.0.0.1:%d/%s/a.txt", port, repo));
        final HttpResponse<String> put = this.client.send(
            VertxMainHttp3PortSharedTest.request(file)
                .PUT(HttpRequest.BodyPublishers.ofString(VertxMainHttp3PortSharedTest.BODY))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        Assertions.assertEquals(201, put.statusCode(), "the upload is stored");
        return this.client.send(
            VertxMainHttp3PortSharedTest.request(file).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        ).body();
    }

    /**
     * Status of the API health check once the API answers it: the API is
     * deployed after the start returns.
     * @param api API port
     * @return Status, {@code -1} when the API never answered
     * @throws Exception On error
     */
    private int health(final int api) throws Exception {
        final HttpRequest req = HttpRequest.newBuilder(
            URI.create(String.format("http://127.0.0.1:%d/api/v1/health", api))
        ).timeout(Duration.ofSeconds(10)).GET().build();
        final long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        int status = -1;
        while (status == -1 && System.nanoTime() < deadline) {
            try {
                final HttpResponse<String> rsp =
                    this.client.send(req, HttpResponse.BodyHandlers.ofString());
                if ("{\"status\":\"ok\"}".equals(rsp.body())) {
                    status = rsp.statusCode();
                } else {
                    Thread.sleep(100L);
                }
            } catch (final ConnectException err) {
                Thread.sleep(100L);
            }
        }
        return status;
    }

    /**
     * The {@code http3_port_shared} failures captured, as
     * {@code <repository.name> <destination.port>: <message>}.
     * @param capture Capture
     * @return Failures
     */
    private static List<String> failures(final LogCapture capture) {
        return capture.action("repo_start").stream()
            .filter(
                (Map<String, Object> event) -> VertxMainHttp3PortSharedTest.REASON.equals(
                    String.valueOf(event.get("event.reason"))
                )
            )
            .map(
                (Map<String, Object> event) -> String.format(
                    "%s %s %s: %s",
                    event.get("repository.name"), event.get("destination.port"),
                    event.get("event.outcome"), event.get("message")
                )
            ).toList();
    }

    /**
     * Expected failure.
     * @param name Repository
     * @param port Its port
     * @param other What else uses the port
     * @return Failure as {@link #failures} renders it
     */
    private static String failure(final String name, final int port, final String other) {
        return String.format(
            "%s %d failure: Repository %s is not started: it asks for HTTP/3, which is not"
                + " available in this version, and its port %d is also used by %s",
            name, port, name, port, other
        );
    }

    /**
     * Number of {@code repo_start} successes of a repository.
     * @param capture Capture
     * @param name Repository
     * @return Count
     */
    private static int started(final LogCapture capture, final String name) {
        return (int) capture.action("repo_start").stream()
            .filter(
                (Map<String, Object> event) -> name.equals(String.valueOf(event.get("repository.name")))
                    && "success".equals(String.valueOf(event.get("event.outcome")))
            ).count();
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
     * Write the configuration of a file repository the server loads.
     * @param name Repository name
     * @param extra More settings, as YAML lines
     * @throws IOException On error
     */
    private void repo(final String name, final String extra) throws IOException {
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
}
