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
package com.auto1.pantera.files;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.message.MapMessage;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * file-proxy cooldown blocks a fetch whose upstream {@code Last-Modified}
 * lies inside the cooldown window, with the file-proxy 403.
 *
 * @since 2.2.9
 */
final class FileProxySliceCooldownTest {

    /**
     * Requested file.
     */
    private static final String PATH = "/tools/cli-1.0.tar.gz";

    @BeforeEach
    void setUp() {
        CooldownResponseRegistry.instance().register(new FileProxyCooldownResponseFactory());
    }

    @Test
    void freshUpstreamFileIsBlocked() {
        final Upstream upstream = new Upstream(Instant.now().minus(Duration.ofHours(1)));
        final Response resp = slice(upstream).response(
            new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        resp.body().asBytesFuture().join();
        MatcherAssert.assertThat(
            "fresh file is refused with 403",
            resp.status().code(),
            new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "403 carries the cooldown marker",
            resp.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the file body is never fetched",
            upstream.gets(),
            new IsEqual<>(0L)
        );
    }

    @Test
    void oldUpstreamFileIsServed() {
        final Upstream upstream = new Upstream(Instant.now().minus(Duration.ofDays(30)));
        final Response resp = slice(upstream).response(
            new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "old file is served",
            new String(resp.body().asBytesFuture().join(), StandardCharsets.UTF_8),
            new IsEqual<>("payload")
        );
        MatcherAssert.assertThat(
            "status 200",
            resp.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void uncachedFileIsRefusedWhileCooldownCannotCheck() {
        final Upstream upstream = new Upstream(Instant.now().minus(Duration.ofDays(30)));
        final Response resp = new FileProxySlice(
            upstream, Cache.NOP, Optional.empty(), "files_proxy", "file-proxy",
            new UncheckedCooldown(), "http://upstream.invalid/",
            Optional.of(new InMemoryStorage())
        ).response(new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY).join();
        resp.body().asBytesFuture().join();
        MatcherAssert.assertThat("refused with 403", resp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "marker",
            resp.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat("the file is never fetched", upstream.gets(), new IsEqual<>(0L));
    }

    /**
     * A refusal names what the client asked for: the path, with the file
     * name as the version, in its text and in its audit record, never the
     * placeholder {@code latest}.
     */
    @Test
    void refusalNamesTheFileItRefuses() {
        final Upstream upstream = new Upstream(Instant.now().minus(Duration.ofDays(30)));
        final Response resp;
        final List<Map<String, Object>> audit;
        try (Audit records = Audit.of("artifact.audit")) {
            resp = new FileProxySlice(
                upstream, Cache.NOP, Optional.empty(), "files_proxy", "file-proxy",
                new UncheckedCooldown(), "http://upstream.invalid/",
                Optional.of(new InMemoryStorage())
            ).response(new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY).join();
            audit = records.events();
        }
        final String body = new String(resp.body().asBytesFuture().join(), StandardCharsets.UTF_8);
        MatcherAssert.assertThat("refused with 403", resp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "the text names the path and the file",
            body.startsWith(PATH + " cli-1.0.tar.gz cannot be checked"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and never the placeholder", body.contains("latest"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat("one audit record", audit.size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "the audit record names the path and the file",
            List.of(audit.get(0).get("package.name"), audit.get(0).get("package.version")),
            new IsEqual<>(List.of(PATH, "cli-1.0.tar.gz"))
        );
    }

    /**
     * Cooldown is asked about the file by the path and the file name, the
     * names its block is stored and listed under.
     */
    @Test
    void cooldownIsAskedAboutTheFile() {
        final WindowCooldown cooldown = new WindowCooldown();
        new FileProxySlice(
            new Upstream(Instant.now().minus(Duration.ofHours(1))), Cache.NOP, Optional.empty(),
            "files_proxy", "file-proxy", cooldown, "http://upstream.invalid/",
            Optional.of(new InMemoryStorage())
        ).response(new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY)
            .join().body().asBytesFuture().join();
        MatcherAssert.assertThat(
            cooldown.asked(), new IsEqual<>(List.of(List.of(PATH, "cli-1.0.tar.gz")))
        );
    }

    @Test
    void cachedFileIsServedWhileCooldownCannotCheck() {
        final InMemoryStorage storage = new InMemoryStorage();
        storage.save(
            new com.auto1.pantera.asto.Key.From(PATH.substring(1)),
            new Content.From("cached".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Upstream upstream = new Upstream(Instant.now());
        final Response resp = new FileProxySlice(
            upstream, Cache.NOP, Optional.empty(), "files_proxy", "file-proxy",
            new UncheckedCooldown(), "http://upstream.invalid/", Optional.of(storage)
        ).response(new RequestLine(RqMethod.GET, PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the cached copy is served",
            new String(resp.body().asBytesFuture().join(), StandardCharsets.UTF_8),
            new IsEqual<>("cached")
        );
        MatcherAssert.assertThat("upstream not asked", upstream.gets(), new IsEqual<>(0L));
    }

    private static FileProxySlice slice(final Slice upstream) {
        return new FileProxySlice(
            upstream, Cache.NOP, Optional.empty(), "files_proxy", "file-proxy",
            new WindowCooldown(), "http://upstream.invalid/", Optional.of(new InMemoryStorage())
        );
    }

    /**
     * Cooldown that cannot check anything.
     */
    private static final class UncheckedCooldown implements CooldownService {
        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Upstream answering HEAD/GET with a fixed Last-Modified.
     */
    private static final class Upstream implements Slice {
        /**
         * Last-Modified value.
         */
        private final String modified;

        /**
         * Methods received.
         */
        private final List<RqMethod> methods = new CopyOnWriteArrayList<>();

        Upstream(final Instant modified) {
            this.modified = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                modified.atOffset(ZoneOffset.UTC)
            );
        }

        long gets() {
            return this.methods.stream().filter(m -> m == RqMethod.GET).count();
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            this.methods.add(line.method());
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .headers(Headers.from(new Header("Last-Modified", this.modified)))
                    .body("payload".getBytes(StandardCharsets.UTF_8))
                    .build()
            );
        }
    }

    /**
     * Cooldown blocking anything the inspector dates within the last 72 h.
     */
    private static final class WindowCooldown implements CooldownService {

        /**
         * Artifact and version of each request evaluated.
         */
        private final List<List<String>> requests = new CopyOnWriteArrayList<>();

        /**
         * Artifact and version of each request evaluated so far.
         *
         * @return Requests
         */
        List<List<String>> asked() {
            return List.copyOf(this.requests);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.requests.add(List.of(request.artifact(), request.version()));
            return inspector.releaseDate(request.artifact(), request.version()).thenApply(
                date -> {
                    final Instant until = date.map(d -> d.plus(Duration.ofHours(72)))
                        .orElse(Instant.EPOCH);
                    if (until.isAfter(Instant.now())) {
                        return CooldownResult.blocked(
                            new CooldownBlock(
                                request.repoType(), request.repoName(), request.artifact(),
                                request.version(), CooldownReason.FRESH_RELEASE,
                                Instant.now(), until, List.of()
                            )
                        );
                    }
                    return CooldownResult.allowed();
                }
            );
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Appender keeping the fields of the records of a logger.
     */
    private static final class Audit extends AbstractAppender implements AutoCloseable {

        /**
         * Records.
         */
        private final List<Map<String, Object>> seen = new CopyOnWriteArrayList<>();

        /**
         * Logger.
         */
        private final Logger logger;

        /**
         * Ctor.
         *
         * @param logger Logger
         */
        private Audit(final Logger logger) {
            super("FileProxySliceCooldownTest", null, null, true, Property.EMPTY_ARRAY);
            this.logger = logger;
        }

        /**
         * Capture the records of a logger.
         *
         * @param name Logger name
         * @return Capture
         */
        static Audit of(final String name) {
            final Audit capture = new Audit((Logger) LogManager.getLogger(name));
            capture.start();
            capture.logger.addAppender(capture);
            capture.logger.setLevel(Level.DEBUG);
            return capture;
        }

        /**
         * Records so far.
         *
         * @return Fields of each record
         */
        List<Map<String, Object>> events() {
            return List.copyOf(this.seen);
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getMessage() instanceof MapMessage<?, ?> map) {
                final Map<String, Object> data = new HashMap<>();
                map.getData().forEach((key, value) -> data.put(String.valueOf(key), value));
                this.seen.add(data);
            }
        }

        @Override
        public void close() {
            this.logger.removeAppender(this);
            this.stop();
        }
    }
}
