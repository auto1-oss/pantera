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
package com.auto1.pantera.cooldown;

import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownCircuitBreaker;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.FilteredMetadataCache;
import com.auto1.pantera.cooldown.metadata.MetadataFilter;
import com.auto1.pantera.cooldown.metadata.MetadataFilterService;
import com.auto1.pantera.cooldown.metadata.MetadataParser;
import com.auto1.pantera.cooldown.metadata.MetadataRewriter;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.publishdate.DbPublishDateRegistry;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.PublishDateRegistry;
import com.auto1.pantera.publishdate.PublishDateSource;
import com.auto1.pantera.publishdate.PublishDateUnavailable;
import com.auto1.pantera.publishdate.RegistryBackedInspector;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcCooldownService} when it cannot check a version: a failed
 * evaluation, a failed release-date lookup and an open breaker are not a
 * verdict ({@link CooldownResult#unchecked()}); a version with no release
 * date at all is allowed; a block it decided but could not save still
 * blocks. Runs on a JDBC stand-in, no database.
 *
 * @since 2.2.21
 */
final class JdbcCooldownServiceCannotCheckTest {

    /**
     * Cooldown window.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Publish-date registry before the test.
     */
    private PublishDateRegistry before;

    @BeforeEach
    void keep() {
        this.before = PublishDateRegistries.instance();
    }

    @AfterEach
    void restore() {
        PublishDateRegistries.installDefault(this.before);
    }

    @Test
    void decidedBlockThatCannotBeSavedStillBlocks() {
        final Jdbc jdbc = new Jdbc(false, true);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(jdbc);
        final Instant released = Instant.now().minus(Duration.ofHours(1));
        final CooldownResult first = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(), new Dated(released)
        ).join();
        MatcherAssert.assertThat("blocked", first.blocked(), new IsEqual<>(true));
        MatcherAssert.assertThat("a verdict", first.evaluated(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "until release + window",
            first.block().orElseThrow().blockedUntil(),
            new IsEqual<>(released.plus(JdbcCooldownServiceCannotCheckTest.WINDOW))
        );
        final CooldownResult again = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(), new Dated(released)
        ).join();
        MatcherAssert.assertThat("still blocked", again.blocked(), new IsEqual<>(true));
        MatcherAssert.assertThat("insert asked again", jdbc.inserts.get(), new IsEqual<>(2));
    }

    @Test
    void duplicateBlockIsNotAFault() {
        // Another node inserted the same block first: the row exists, the
        // version is blocked, and the database did not fail.
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true, "23505"), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        final CooldownResult first = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("blocked", first.blocked(), new IsEqual<>(true));
        final CooldownResult next = service.evaluate(
            new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
            new Dated(Instant.now().minus(Duration.ofDays(30)))
        ).join();
        MatcherAssert.assertThat(
            "the breaker stays closed", next.evaluated(), new IsEqual<>(true)
        );
    }

    @Test
    void failedInsertIsAFault() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat(
            service.evaluate(
                new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
                new Dated(Instant.now().minus(Duration.ofDays(30)))
            ).join().evaluated(),
            new IsEqual<>(false)
        );
    }

    @Test
    void failedReleaseDateLookupIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Failing()).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void fileProxyHeadThatNeverAnswersIsRefusedAsUnchecked() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final AtomicInteger gets = new AtomicInteger();
        final AtomicInteger heads = new AtomicInteger();
        final com.auto1.pantera.http.Slice silent = (line, headers, body) -> {
            if (line.method() == com.auto1.pantera.http.rq.RqMethod.GET) {
                gets.incrementAndGet();
            } else {
                heads.incrementAndGet();
            }
            return new CompletableFuture<>();
        };
        com.auto1.pantera.cooldown.response.CooldownResponseRegistry.instance()
            .register(new com.auto1.pantera.files.FileProxyCooldownResponseFactory());
        // The publish-date registry installed above is put back by restore().
        final long start = System.nanoTime();
        final com.auto1.pantera.http.Response resp = new com.auto1.pantera.files.FileProxySlice(
            silent, com.auto1.pantera.asto.cache.Cache.NOP, Optional.empty(), "files",
            "file-proxy", JdbcCooldownServiceCannotCheckTest.service(new Jdbc(false, false)),
            "http://upstream.invalid/", Optional.of(new com.auto1.pantera.asto.memory.InMemoryStorage())
        ).response(
            new com.auto1.pantera.http.rq.RequestLine(
                com.auto1.pantera.http.rq.RqMethod.GET, "/tools/cli-1.0.tar.gz"
            ),
            com.auto1.pantera.http.Headers.EMPTY, com.auto1.pantera.asto.Content.EMPTY
        ).orTimeout(30, java.util.concurrent.TimeUnit.SECONDS).join();
        final long millis = (System.nanoTime() - start) / 1_000_000L;
        MatcherAssert.assertThat("refused", resp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "as cooldown_unavailable, the H2 policy",
            resp.headers().values("X-Pantera-Cooldown"),
            new IsEqual<>(List.of(CooldownVerdicts.UNAVAILABLE))
        );
        MatcherAssert.assertThat("the date was asked for", heads.get(), new IsEqual<>(1));
        MatcherAssert.assertThat("the file is never fetched", gets.get(), new IsEqual<>(0));
        MatcherAssert.assertThat(
            "the inspector gave up at the service's timeout, not later: " + millis + " ms",
            millis < 10_000L, new IsEqual<>(true)
        );
    }

    @Test
    void failedLookupIsNotRememberedAsAllowed() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true)
        );
        service.evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Failing()).join();
        final CooldownResult res = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat(res.blocked(), new IsEqual<>(true));
    }

    @Test
    void failedPublishDateLookupIsNotAVerdict() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.failedFuture(
                new IllegalStateException("publish dates unavailable")
            )
        );
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluateWithKnownDate(
            JdbcCooldownServiceCannotCheckTest.request(), Optional.empty()
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void noReleaseDateIsAllowed() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Dated(null)).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("a verdict", res.evaluated(), new IsEqual<>(true));
    }

    @Test
    void noReleaseDateIsRememberedLikeAnyAllowedVersion() {
        // "No date" is an answer of the date source, not a failure: the
        // allowed verdict is kept for the full time, like any other.
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final CooldownRequest request = JdbcCooldownServiceCannotCheckTest.request();
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluate(request, new Dated(null)).join();
        MatcherAssert.assertThat("allowed", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "remembered for the full time",
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofHours(23)) > 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void tagNotSeenYetIsRememberedAsAllowedOnlyWhileTagsSeenAre() {
        // A Docker proxy reads the date of a tag only when the tag is
        // fetched: a tag in a list that nobody pulled through it has no date
        // yet. Allowed, but not for the full time: no longer than the proxy
        // remembers the tags it has seen.
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final CooldownRequest request = new CooldownRequest(
            "docker-proxy", "docker", "library/busybox", "1.37", "alice", Instant.now()
        );
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluate(request, new com.auto1.pantera.docker.cache.DockerProxyCooldownInspector())
            .join();
        MatcherAssert.assertThat("allowed", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "remembered no longer than a seen tag",
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(
                    com.auto1.pantera.docker.cache.DockerProxyCooldownInspector.SEEN
                ) <= 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void tagSeenWithoutADateIsRememberedLikeAnyAllowedVersion() {
        // The proxy read the image config of the tag and it has no created
        // time: "no date" is final.
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final CooldownRequest request = new CooldownRequest(
            "docker-proxy", "docker", "library/busybox", "1.37", "alice", Instant.now()
        );
        final com.auto1.pantera.docker.cache.DockerProxyCooldownInspector inspector =
            new com.auto1.pantera.docker.cache.DockerProxyCooldownInspector();
        inspector.register(
            "library/busybox", "1.37", Optional.empty(), "alice", "docker", Optional.empty()
        );
        JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluate(request, inspector).join();
        MatcherAssert.assertThat(
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofHours(23)) > 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void dateNotKnownYetIsReevaluatedOnceItsTimeIsUp() throws Exception {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        );
        final CooldownRequest request = JdbcCooldownServiceCannotCheckTest.request();
        final Learning inspector = new Learning(Duration.ofMillis(300L));
        MatcherAssert.assertThat(
            "no date yet: allowed",
            service.evaluate(request, inspector).join().blocked(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "remembered for the time the inspector gives only",
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofMillis(300L)) <= 0,
            new IsEqual<>(true)
        );
        // The inspector learns the date: the version was released an hour ago.
        inspector.date = Instant.now().minus(Duration.ofHours(1));
        final long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10L);
        while (cache.expiresIn(request.repoName(), request.artifact(), request.version())
            .isPresent() && System.nanoTime() < end) {
            java.util.concurrent.TimeUnit.MILLISECONDS.sleep(50L);
        }
        MatcherAssert.assertThat(
            "evaluated again, with the date: blocked",
            service.evaluate(request, inspector).join().blocked(), new IsEqual<>(true)
        );
    }

    @Test
    void dateNotKnownYetIsNeverRememberedLongerThanAnAllowedVersion() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofMinutes(5), null);
        final CooldownRequest request = JdbcCooldownServiceCannotCheckTest.request();
        JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluate(request, new Learning(Duration.ofHours(1))).join();
        MatcherAssert.assertThat(
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofMinutes(5)) <= 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void noReleaseDateFromTheTableIsRememberedLikeAnyAllowedVersion() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final CooldownRequest request = JdbcCooldownServiceCannotCheckTest.request();
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluateWithKnownDate(request, Optional.empty()).join();
        MatcherAssert.assertThat("allowed", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("a verdict", res.evaluated(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "remembered for the full time",
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofHours(23)) > 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void failedPublishDateTableCountsAgainstTheBreaker() {
        // A list asks the table only (CACHE_ONLY); the table cannot be read.
        PublishDateRegistries.installDefault(
            new DbPublishDateRegistry(new Jdbc(true, false).source(), Map.of())
        );
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        MatcherAssert.assertThat(
            "not a verdict",
            service.evaluateWithKnownDate(
                JdbcCooldownServiceCannotCheckTest.request(), Optional.empty()
            ).join().evaluated(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the database failed: the breaker opened",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(false)
        );
    }

    @Test
    void failedPublishDateTableCountsAgainstTheBreakerOnTheNetworkPath() {
        // A download asks the table, then the source (NETWORK_FALLBACK); the
        // table cannot be read.
        final DbPublishDateRegistry registry = new DbPublishDateRegistry(
            new Jdbc(true, false).source(),
            Map.of("npm-proxy", JdbcCooldownServiceCannotCheckTest.source(Instant.EPOCH))
        );
        PublishDateRegistries.installDefault(registry);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        MatcherAssert.assertThat(
            "not a verdict",
            service.evaluate(
                JdbcCooldownServiceCannotCheckTest.request(),
                new RegistryBackedInspector("npm-proxy", registry)
            ).join().evaluated(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the database failed: the breaker opened",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(false)
        );
    }

    @Test
    void dateSourceOutageDoesNotOpenTheBreaker() {
        // The date source is down while metadata traffic goes on: each list
        // backfills its dates (NETWORK_FALLBACK, the failure is remembered),
        // then evaluates without a date (CACHE_ONLY, the remembered failure
        // is replayed); downloads ask the source as well. The database works.
        final DbPublishDateRegistry registry = new DbPublishDateRegistry(
            new Jdbc(false, false).source(),
            Map.of("npm-proxy", JdbcCooldownServiceCannotCheckTest.source(null))
        );
        PublishDateRegistries.installDefault(registry);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        final CooldownInspector network = new RegistryBackedInspector("npm-proxy", registry);
        for (int idx = 0; idx < 20; idx += 1) {
            final CooldownRequest request = new CooldownRequest(
                "npm-proxy", "npm", "left-pad", "1." + idx + ".0", "alice", Instant.now()
            );
            registry.publishDate(
                request.repoType(), request.artifact(), request.version(),
                PublishDateRegistry.Mode.NETWORK_FALLBACK
            ).exceptionally(err -> Optional.empty()).join();
            MatcherAssert.assertThat(
                "list " + idx + ": not a verdict",
                service.evaluateWithKnownDate(request, Optional.empty()).join().evaluated(),
                new IsEqual<>(false)
            );
            MatcherAssert.assertThat(
                "download " + idx + ": not a verdict",
                service.evaluate(request, network).join().evaluated(),
                new IsEqual<>(false)
            );
        }
        MatcherAssert.assertThat(
            "a source outage is no database failure: the breaker stays closed",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(true)
        );
    }

    @Test
    void listNeverAllowsAVersionWhoseDateLookupTimedOut() throws Exception {
        // The registry backfill of 2.0.0 does not answer within the list's
        // 2 s budget; the table has no row for it (CACHE_ONLY: none).
        PublishDateRegistries.installDefault(
            new PublishDateRegistry() {
                @Override
                public CompletableFuture<Optional<Instant>> publishDate(
                    final String type, final String name, final String version
                ) {
                    return new CompletableFuture<>();
                }

                @Override
                public CompletableFuture<Optional<Instant>> publishDate(
                    final String type, final String name, final String version, final Mode mode
                ) {
                    final CompletableFuture<Optional<Instant>> res;
                    if (mode == Mode.CACHE_ONLY) {
                        res = CompletableFuture.completedFuture(Optional.empty());
                    } else {
                        res = new CompletableFuture<>();
                    }
                    return res;
                }
            }
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        );
        final java.util.concurrent.atomic.AtomicReference<FilteredMetadataCache.CacheEntry> entry =
            new java.util.concurrent.atomic.AtomicReference<>();
        final byte[] out = new MetadataFilterService(
            service, new CooldownSettings(true, JdbcCooldownServiceCannotCheckTest.WINDOW), cache,
            new FilteredMetadataCache() {
                @Override
                public CompletableFuture<FilteredMetadataCache.CacheEntry> getEntry(
                    final String type, final String name, final String variant,
                    final String pkg,
                    final java.util.function.Supplier<
                        CompletableFuture<FilteredMetadataCache.CacheEntry>> loader
                ) {
                    return super.getEntry(
                        type, name, variant, pkg,
                        () -> loader.get().thenApply(
                            computed -> {
                                entry.set(computed);
                                return computed;
                            }
                        )
                    );
                }
            },
            ForkJoinPool.commonPool(), 50
        ).filterMetadata(
            "npm-proxy", "npm", "left-pad", new byte[0],
            new Versions(Map.of("1.0.0", Instant.now().minus(Duration.ofDays(30)))),
            new Versions(Map.of()), new Versions(Map.of())
        ).get();
        MatcherAssert.assertThat(
            "the version whose date lookup timed out is hidden",
            new String(out, java.nio.charset.StandardCharsets.UTF_8), new IsEqual<>("1.0.0")
        );
        MatcherAssert.assertThat(
            "the list says cooldown could not check it: kept for seconds only",
            entry.get().earliestBlockedUntil().orElseThrow().isAfter(
                Instant.now().plusSeconds(CooldownVerdicts.RETRY_AFTER)
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "no verdict on it is remembered",
            cache.expiresIn("npm", "left-pad", "2.0.0"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "a following download of it, not cached yet, is refused",
            CooldownVerdicts.refusesDownload(
                service.evaluate(
                    new CooldownRequest(
                        "npm-proxy", "npm", "left-pad", "2.0.0", "alice", Instant.now()
                    ),
                    new Failing()
                ).join(),
                false
            ),
            new IsEqual<>(true)
        );
    }

    /**
     * Whether the service still evaluates: its breaker is closed. Asks for
     * a version released long ago, which a working service allows.
     *
     * @param service Service
     * @return True when the answer is a verdict
     */
    private static boolean closedFor(final JdbcCooldownService service) {
        return service.evaluate(
            new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
            new Dated(Instant.now().minus(Duration.ofDays(30)))
        ).join().evaluated();
    }

    /**
     * Date source of npm-proxy.
     *
     * @param date Date it answers; null for a source that is down
     * @return Source
     */
    private static PublishDateSource source(final Instant date) {
        return new PublishDateSource() {
            @Override
            public String repoType() {
                return "npm-proxy";
            }

            @Override
            public String sourceId() {
                return "test";
            }

            @Override
            public CompletableFuture<Optional<Instant>> fetch(
                final String name, final String version
            ) {
                final CompletableFuture<Optional<Instant>> res;
                if (date == null) {
                    res = CompletableFuture.failedFuture(
                        new IllegalStateException("429 Too Many Requests")
                    );
                } else {
                    res = CompletableFuture.completedFuture(Optional.of(date));
                }
                return res;
            }
        };
    }

    @Test
    void tableFailureOfALookupOutsideTheServiceCountsAgainstTheBreaker() {
        // A Maven proxy looks the date of an artifact up itself, before it
        // asks for the verdict; the publish-date table cannot be read.
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        service.releaseDateFailed(
            JdbcCooldownServiceCannotCheckTest.request(),
            new java.util.concurrent.CompletionException(
                PublishDateUnavailable.ofDatabase(
                    "npm-proxy left-pad 1.3.0", new SQLException("database unavailable")
                )
            )
        );
        MatcherAssert.assertThat(
            "the database failed: the breaker opened",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(false)
        );
    }

    @Test
    void sourceFailureOfALookupOutsideTheServiceDoesNotCount() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        service.releaseDateFailed(
            JdbcCooldownServiceCannotCheckTest.request(),
            new PublishDateUnavailable(
                "npm-proxy left-pad 1.3.0", new IllegalStateException("429 Too Many Requests")
            )
        );
        service.releaseDateFailed(
            JdbcCooldownServiceCannotCheckTest.request(),
            new java.util.concurrent.TimeoutException()
        );
        MatcherAssert.assertThat(
            "a date source that failed is no database failure: the breaker stays closed",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(true)
        );
    }

    @Test
    void listBackfillThatCannotReadTheTableCountsAgainstTheBreaker() throws Exception {
        // The list asks the table for the dates of its versions (the date
        // backfill); the table cannot be read. The cooldown table works.
        PublishDateRegistries.installDefault(
            new DbPublishDateRegistry(new Jdbc(true, false).source(), Map.of())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        new MetadataFilterService(
            service, new CooldownSettings(true, JdbcCooldownServiceCannotCheckTest.WINDOW), cache,
            new FilteredMetadataCache(), ForkJoinPool.commonPool(), 50
        ).filterMetadata(
            "npm-proxy", "npm", "left-pad", new byte[0],
            new Versions(Map.of("1.0.0", Instant.now().minus(Duration.ofDays(30)))),
            new Versions(Map.of()), new Versions(Map.of())
        ).get();
        MatcherAssert.assertThat(
            "the database failed: the breaker opened",
            JdbcCooldownServiceCannotCheckTest.closedFor(service), new IsEqual<>(false)
        );
    }

    @Test
    void storedVerdictWithoutARowIsEmpty() {
        MatcherAssert.assertThat(
            JdbcCooldownServiceCannotCheckTest.service(new Jdbc(false, false))
                .storedVerdict(JdbcCooldownServiceCannotCheckTest.request()).join(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void storedVerdictThatCannotBeReadFailsAndCountsAgainstTheBreaker() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(true, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        MatcherAssert.assertThat(
            "the row cannot be read",
            service.storedVerdict(JdbcCooldownServiceCannotCheckTest.request())
                .handle((row, err) -> err != null).join(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the breaker is open: no row is read",
            service.storedVerdict(JdbcCooldownServiceCannotCheckTest.request()).join(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void failedEvaluationIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(true, false)
        ).evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void failedKnownDateEvaluationIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(true, false)
        ).evaluateWithKnownDate(
            JdbcCooldownServiceCannotCheckTest.request(),
            Optional.of(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void windowIsTheOneInForce() {
        MatcherAssert.assertThat(
            JdbcCooldownServiceCannotCheckTest.service(new Jdbc(true, true))
                .window(JdbcCooldownServiceCannotCheckTest.request()),
            new IsEqual<>(JdbcCooldownServiceCannotCheckTest.WINDOW)
        );
    }

    private static JdbcCooldownService service(final Jdbc jdbc) {
        return JdbcCooldownServiceCannotCheckTest.service(
            jdbc, new CooldownCache(), JdbcCooldownServiceCannotCheckTest.closed()
        );
    }

    private static JdbcCooldownService service(
        final Jdbc jdbc, final CooldownCache cache, final CooldownCircuitBreaker breaker
    ) {
        return new JdbcCooldownService(
            new CooldownSettings(true, JdbcCooldownServiceCannotCheckTest.WINDOW),
            new CooldownRepository(jdbc.source()),
            ForkJoinPool.commonPool(), cache, breaker
        );
    }

    /**
     * A breaker that stays closed for the test.
     * @return Breaker
     */
    private static CooldownCircuitBreaker closed() {
        return new CooldownCircuitBreaker(1000, Duration.ofHours(1), 1);
    }

    private static CooldownRequest request() {
        return new CooldownRequest(
            "npm-proxy", "npm", "left-pad", "1.3.0", "alice", Instant.now()
        );
    }

    /**
     * JDBC stand-in: no block rows; queries and inserts fail on demand.
     */
    private static final class Jdbc {

        /**
         * Whether a query fails.
         */
        private final boolean queries;

        /**
         * Whether an insert fails.
         */
        private final boolean insertsFail;

        /**
         * Inserts asked for.
         */
        private final AtomicInteger inserts = new AtomicInteger();

        /**
         * SQL state of a failed insert, null for none.
         */
        private final String state;

        Jdbc(final boolean queries, final boolean inserts) {
            this(queries, inserts, null);
        }

        Jdbc(final boolean queries, final boolean inserts, final String state) {
            this.queries = queries;
            this.insertsFail = inserts;
            this.state = state;
        }

        DataSource source() {
            return (DataSource) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    final Object res;
                    if ("getConnection".equals(method.getName())) {
                        res = this.connection();
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    final Object res;
                    if (method.getName().startsWith("prepare")) {
                        res = this.statement((String) args[0]);
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private PreparedStatement statement(final String sql) {
            final boolean insert = sql.trim().toUpperCase(Locale.ROOT).startsWith("INSERT");
            return (PreparedStatement) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    final Object res;
                    if ("executeQuery".equals(method.getName())) {
                        if (this.queries) {
                            throw new SQLException("database unavailable");
                        }
                        res = Jdbc.empty();
                    } else if ("executeUpdate".equals(method.getName())) {
                        if (insert) {
                            this.inserts.incrementAndGet();
                        }
                        if (insert && this.insertsFail) {
                            throw new SQLException("insert refused", this.state);
                        }
                        res = 1;
                    } else if ("getGeneratedKeys".equals(method.getName())) {
                        res = Jdbc.empty();
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private static ResultSet empty() {
            return (ResultSet) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> Jdbc.none(method.getReturnType())
            );
        }

        private static Object none(final Class<?> type) {
            final Object res;
            if (type == boolean.class) {
                res = false;
            } else if (type == int.class) {
                res = 0;
            } else if (type == long.class) {
                res = 0L;
            } else {
                res = null;
            }
            return res;
        }
    }

    /**
     * Inspector that knows one release date, or none.
     */
    private static final class Dated implements CooldownInspector {

        /**
         * Release date, null for none.
         */
        private final Instant date;

        Dated(final Instant date) {
            this.date = date;
        }

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.ofNullable(this.date));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector that has no date for a version yet and may learn it later:
     * its "no date" is not final.
     */
    private static final class Learning implements CooldownInspector {

        /**
         * How long its "no date" may be remembered.
         */
        private final Duration until;

        /**
         * Release date once learnt, null before.
         */
        private volatile Instant date;

        Learning(final Duration until) {
            this.until = until;
        }

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.ofNullable(this.date));
        }

        @Override
        public Optional<Duration> undatedFor(final String artifact, final String version) {
            final Optional<Duration> res;
            if (this.date == null) {
                res = Optional.of(this.until);
            } else {
                res = Optional.empty();
            }
            return res;
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Metadata of the versions 1.0.0 and 2.0.0, with the inline release
     * dates it is given; a filter and a writer of it as well (comma-joined
     * versions).
     */
    private static final class Versions implements MetadataParser<List<String>>,
        MetadataFilter<List<String>>, MetadataRewriter<List<String>> {

        /**
         * Inline release dates.
         */
        private final Map<String, Instant> dates;

        Versions(final Map<String, Instant> dates) {
            this.dates = dates;
        }

        @Override
        public List<String> parse(final byte[] bytes) {
            return List.of("1.0.0", "2.0.0");
        }

        @Override
        public List<String> extractVersions(final List<String> metadata) {
            return metadata;
        }

        @Override
        public Optional<String> getLatestVersion(final List<String> metadata) {
            return Optional.of("1.0.0");
        }

        @Override
        public Map<String, Instant> extractReleaseDates(final List<String> metadata) {
            return this.dates;
        }

        @Override
        public List<String> filter(final List<String> metadata, final java.util.Set<String> hidden) {
            return metadata.stream().filter(ver -> !hidden.contains(ver)).toList();
        }

        @Override
        public List<String> updateLatest(final List<String> metadata, final String latest) {
            return metadata;
        }

        @Override
        public byte[] rewrite(final List<String> metadata) {
            return String.join(",", metadata).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public String contentType() {
            return "application/json";
        }
    }

    /**
     * Inspector whose release-date lookup fails.
     */
    private static final class Failing implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.failedFuture(new IllegalStateException("upstream down"));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
