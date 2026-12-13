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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ArtifactEvent;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;

/**
 * A registry that serves one module, {@code example/net/aws} 1.0.0, from a
 * GitHub repository, and the repository's archive at codeload, each set up
 * for one test; requests go through the whole {@link TerraformProxySlice}.
 *
 * @since 2.2.21
 */
final class ModuleFixture {

    /**
     * Now, as the cooldown of the tests sees it.
     */
    static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    /**
     * Client-facing base of the repository.
     */
    static final String BASE = "https://pantera.example.com/tf";

    /**
     * The module's source at the registry.
     */
    static final String SOURCE = "git::https://github.com/example-org/terraform-example-net?ref=v1.0.0";

    /**
     * The archive of the source's ref.
     */
    static final String ARCHIVE =
        "https://codeload.github.com/example-org/terraform-example-net/tar.gz/v1.0.0";

    /**
     * The download answer at the registry.
     */
    static final String DOWNLOAD = "https://registry.example.com/v1/modules/example/net/aws/1.0.0/download";

    /**
     * Storage key of the archive.
     */
    static final Key KEY = new Key.From("modules/example/net/aws/1.0.0.tar.gz");

    /**
     * Top directory of the archives GitHub serves.
     */
    static final String TOP = "terraform-example-net-0123abc/";

    /**
     * Hosts.
     */
    final FakeHosts hosts = new FakeHosts();

    /**
     * Storage.
     */
    final ProviderPackageSliceTest.CountingStorage storage;

    /**
     * Cooldown.
     */
    final ProviderDownloadSliceTest.Cool cooldown = new ProviderDownloadSliceTest.Cool();

    /**
     * Events queued.
     */
    final Queue<ArtifactEvent> events = new ConcurrentLinkedQueue<>();

    /**
     * Release date the registry gives the version.
     */
    Optional<Instant> released = Optional.of(NOW.minus(Duration.ofDays(30)));

    /**
     * Where the registry says the module is.
     */
    String location = ModuleFixture.SOURCE;

    /**
     * Whether the registry answers as OpenTofu's does: 200 with the location
     * in a JSON body, instead of 204 with {@code X-Terraform-Get}.
     */
    boolean tofu;

    /**
     * Hosts a download may be fetched from.
     */
    Set<String> allowed = Set.of("codeload.github.com");

    /**
     * Cooldown window in force.
     */
    Duration window = Duration.ofDays(7);

    /**
     * Whether the registry's v2 API (release dates) fails.
     */
    boolean v2Down;

    /**
     * What codeload answers for the archive.
     */
    Supplier<Response> archive = () -> ModuleFixture.tgz(ModuleFixture.repository().bytes());

    /**
     * The slice, built on first use and kept, as the repository keeps it.
     */
    private Slice built;

    ModuleFixture(final Storage origin) {
        this.storage = new ProviderPackageSliceTest.CountingStorage(origin);
        this.hosts.serve("registry.example.com", this::registry);
        this.hosts.serve(
            "codeload.github.com",
            (line, headers, body) -> CompletableFuture.completedFuture(
                ModuleFixture.ARCHIVE.endsWith(line.uri().getPath()) ? this.archive.get()
                    : ResponseBuilder.notFound().build()
            )
        );
    }

    /**
     * The repository at the ref, as GitHub archives it.
     *
     * @return Archive
     */
    static Tgz repository() {
        return new Tgz()
            .pax("0123abc0123abc0123abc0123abc0123abc0123a")
            .dir(ModuleFixture.TOP)
            .file(ModuleFixture.TOP + "main.tf", "module code\n")
            .dir(ModuleFixture.TOP + "modules/")
            .dir(ModuleFixture.TOP + "modules/vpc/")
            .file(ModuleFixture.TOP + "modules/vpc/main.tf", "vpc code\n");
    }

    /**
     * Codeload's answer with an archive.
     *
     * @param bytes Archive
     * @return Answer
     */
    static Response tgz(final byte[] bytes) {
        return ResponseBuilder.ok().header("Content-Type", "application/x-gzip").body(bytes)
            .build();
    }

    /**
     * Ask a path.
     *
     * @param path Path
     * @return Answer, its body read
     * @throws Exception On failure
     */
    Answer ask(final String path) throws Exception {
        return this.ask(path, Headers.EMPTY);
    }

    /**
     * Ask a path.
     *
     * @param path Path
     * @param extra More request headers
     * @return Answer, its body read
     * @throws Exception On failure
     */
    Answer ask(final String path, final Headers extra) throws Exception {
        final String slot = RequestReasons.instance().open();
        final Response res = this.response(path, this.headers(slot, extra));
        final byte[] body = res.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        return new Answer(res, body, RequestReasons.instance().close(slot));
    }

    /**
     * Ask a path; the body is the caller's.
     *
     * @param path Path
     * @param headers Request headers
     * @return Answer
     * @throws Exception On failure
     */
    Response response(final String path, final Headers headers) throws Exception {
        return this.slice().response(
            new RequestLine(RqMethod.GET, path), headers, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
    }

    /**
     * Request headers with the base URL and a reason slot.
     *
     * @param slot Reason slot
     * @param extra More headers
     * @return Headers
     */
    Headers headers(final String slot, final Headers extra) {
        final Headers headers = new Headers()
            .add(ClientBaseUrl.HEADER, ModuleFixture.BASE)
            .add(RequestReasons.SLOT_HEADER, slot);
        headers.addAll(extra);
        return headers;
    }

    /**
     * The stored archive.
     *
     * @return Bytes, when stored
     */
    Optional<byte[]> stored() {
        final Optional<byte[]> res;
        if (this.storage.origin().exists(ModuleFixture.KEY).join()) {
            res = Optional.of(this.storage.origin().value(ModuleFixture.KEY).join().asBytes());
        } else {
            res = Optional.empty();
        }
        return res;
    }

    /**
     * Wait for the archive to be stored.
     *
     * @throws InterruptedException When interrupted
     */
    void awaitStored() throws InterruptedException {
        for (int tick = 0; tick < 500 && this.stored().isEmpty(); ++tick) {
            Thread.sleep(20L);
        }
        MatcherAssert.assertThat(
            "stored in time", this.stored().isPresent(), new IsEqual<>(true)
        );
    }

    /**
     * Wait for an event.
     *
     * @return The first event
     * @throws InterruptedException When interrupted
     */
    ArtifactEvent awaitEvent() throws InterruptedException {
        for (int tick = 0; tick < 500 && this.events.isEmpty(); ++tick) {
            Thread.sleep(20L);
        }
        MatcherAssert.assertThat("an event in time", this.events.isEmpty(), new IsEqual<>(false));
        return this.events.peek();
    }

    /**
     * Whether anything is stored.
     *
     * @return True when the storage holds a key
     */
    boolean anythingStored() {
        return !this.storage.origin().list(Key.ROOT).join().isEmpty();
    }

    /**
     * Headers of a Troubleshoot replay.
     *
     * @return Headers
     */
    static Headers replay() {
        return new Headers().add(RequestTrace.HEADER, "replay");
    }

    /**
     * The slice.
     *
     * @return Slice
     */
    Slice slice() {
        if (this.built == null) {
            this.built = new TerraformProxySlice(
                this.hosts, URI.create("https://registry.example.com"), this.storage, "tf",
                this.cooldown, new WatchedKeyring(), new InMemoryShasumPins(), this.allowed,
                Optional.of(this.events), () -> this.window
            );
        }
        return this.built;
    }

    private CompletableFuture<Response> registry(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final String path = line.uri().getPath();
        final Response res;
        if ("/v1/modules/example/net/aws/versions".equals(path)) {
            final JsonObjectBuilder ver = Json.createObjectBuilder().add("version", "1.0.0");
            this.released.ifPresent(when -> ver.add("discovered", when.toString()));
            res = ResponseBuilder.ok().jsonBody(
                Json.createObjectBuilder().add(
                    "modules",
                    Json.createArrayBuilder().add(
                        Json.createObjectBuilder()
                            .add("source", "example/net/aws")
                            .add("versions", Json.createArrayBuilder().add(ver))
                    )
                ).build()
            ).build();
        } else if (this.v2Down && path.startsWith("/v2/")) {
            res = ResponseBuilder.internalError().build();
        } else if ("/v1/modules/example/net/aws/1.0.0/download".equals(path)) {
            if (this.tofu) {
                res = ResponseBuilder.ok().jsonBody(
                    Json.createObjectBuilder().add("location", this.location).build()
                ).build();
            } else {
                res = ResponseBuilder.noContent().header("X-Terraform-Get", this.location).build();
            }
        } else {
            res = ResponseBuilder.notFound().build();
        }
        return CompletableFuture.completedFuture(res);
    }

    /**
     * An answer and its body.
     *
     * @param response Answer
     * @param body Body
     * @param reason Reason noted for the access record
     * @since 2.2.21
     */
    record Answer(Response response, byte[] body, Optional<String> reason) {

        RsStatus status() {
            return this.response.status();
        }

        String text() {
            return new String(this.body, StandardCharsets.UTF_8);
        }

        JsonObject json() {
            return Json.createReader(new StringReader(this.text())).readObject();
        }

        /**
         * A header, when the answer has it.
         *
         * @param name Name
         * @return First value
         */
        Optional<String> header(final String name) {
            return this.response.headers().values(name).stream().findFirst();
        }
    }
}
