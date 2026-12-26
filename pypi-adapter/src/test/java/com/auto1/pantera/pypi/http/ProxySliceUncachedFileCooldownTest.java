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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.pypi.cooldown.PypiCooldownResponseFactory;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.logging.log4j.ThreadContext;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A distribution file a PyPI proxy does not hold is judged by cooldown with
 * the release date the project page gives its version (the earliest upload
 * time of the version's files, as the page filter dates it), before anything
 * is fetched: a client that asks for a file before the project page (a lock
 * file, a direct link) gets the version refused while it is inside the
 * cooldown window, instead of a copy that is then served from the cache for
 * good. The proxy is built the way the server builds it:
 * {@link CachedPyProxySlice} over {@link PyProxySlice}, both on one storage.
 *
 * @since 2.2.21
 */
final class ProxySliceUncachedFileCooldownTest {

    /**
     * Source of repository names: the negative cache is shared.
     */
    private static final AtomicInteger REPOS = new AtomicInteger();

    /**
     * Cooldown window of the tests.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Project page as the proxy asks the upstream for it.
     */
    private static final String UPSTREAM_PAGE = "/simple/example-pkg/";

    /**
     * Storage key of the project page: the proxy keeps the PEP 691 document.
     */
    private static final Key PAGE_KEY = new Key.From("example-pkg.json");

    /**
     * Directory of the files at the upstream and in the proxy.
     */
    private static final String DIR = "/packages/aa/bb/";

    /**
     * Wheel of the version under test.
     */
    private static final String WHEEL = "example_pkg-1.0.1-py3-none-any.whl";

    /**
     * Wheel of an older version.
     */
    private static final String OLD_WHEEL = "example_pkg-1.0.0-py3-none-any.whl";

    /**
     * Repository storage.
     */
    private Storage storage;

    /**
     * Artifact events of the proxy.
     */
    private Queue<ProxyArtifactEvent> events;

    /**
     * Upstream.
     */
    private FakeUpstream upstream;

    /**
     * Cooldown.
     */
    private WindowCooldown cooldown;

    @BeforeEach
    void init() {
        CooldownResponseRegistry.instance().register(
            new PypiCooldownResponseFactory(), "pypi-proxy"
        );
        this.storage = new InMemoryStorage();
        this.events = new ConcurrentLinkedQueue<>();
        this.upstream = new FakeUpstream();
        this.cooldown = new WindowCooldown(true);
    }

    @Test
    @Timeout(60)
    void refusesAFileOfAVersionThePageDatesInsideTheWindow() throws Exception {
        final Instant released = Instant.now().minus(Duration.ofDays(1));
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                ProxySliceUncachedFileCooldownTest.OLD_WHEEL, "2020-01-01T00:00:00Z",
                ProxySliceUncachedFileCooldownTest.WHEEL, released.toString()
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("refused", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "as a version cooldown blocks",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "judged by the date the page gives the version",
            this.cooldown.calls(),
            new IsEqual<>(List.of("dated example-pkg 1.0.1 " + released))
        );
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
        this.assertNotStored(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat(
            "no event for the search index", this.events.size(), new IsEqual<>(0)
        );
        this.awaitStored(ProxySliceUncachedFileCooldownTest.PAGE_KEY);
        MatcherAssert.assertThat(
            "the page is kept for the requests that follow",
            this.storage.exists(ProxySliceUncachedFileCooldownTest.PAGE_KEY).join(),
            new IsEqual<>(true)
        );
    }

    @Test
    @Timeout(60)
    void servesAndStoresAFileOfAVersionOlderThanTheWindow() throws Exception {
        final Instant released = Instant.now().minus(Duration.ofDays(30));
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                ProxySliceUncachedFileCooldownTest.WHEEL, released.toString()
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("served", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "with the upstream's bytes",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS),
                StandardCharsets.UTF_8),
            new IsEqual<>(ProxySliceUncachedFileCooldownTest.WHEEL)
        );
        MatcherAssert.assertThat(
            "judged by the date the page gives the version",
            this.cooldown.calls(),
            new IsEqual<>(List.of("dated example-pkg 1.0.1 " + released))
        );
        this.awaitStored(
            ProxySliceUncachedFileCooldownTest.fileKey(ProxySliceUncachedFileCooldownTest.WHEEL)
        );
        MatcherAssert.assertThat(
            "stored",
            this.storage.exists(ProxySliceUncachedFileCooldownTest.fileKey(
                ProxySliceUncachedFileCooldownTest.WHEEL
            )).join(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "one event for the search index", this.events.size(), new IsEqual<>(1)
        );
    }

    @Test
    @Timeout(60)
    void judgesAVersionThePageListsWithoutADateAsBefore() throws Exception {
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(ProxySliceUncachedFileCooldownTest.WHEEL, null)
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat(
            "a version without a release date is allowed",
            rsp.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "and judged without a date, as before",
            this.cooldown.calls(), new IsEqual<>(List.of("undated example-pkg 1.0.1"))
        );
    }

    @Test
    @Timeout(60)
    void refusesAFileWhileThePageAnswersAServerError() throws Exception {
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> CompletableFuture.completedFuture(ResponseBuilder.internalError().build())
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        this.assertUnavailable();
    }

    @Test
    @Timeout(60)
    void refusesAFileWhileThePageCannotBeFetched() throws Exception {
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> CompletableFuture.failedFuture(new ConnectException("Connection refused"))
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        this.assertUnavailable();
    }

    @Test
    @Timeout(60)
    void refreshesAStoredPageThatDoesNotListTheVersion() throws Exception {
        this.storage.save(
            ProxySliceUncachedFileCooldownTest.PAGE_KEY,
            new Content.From(
                ProxySliceUncachedFileCooldownTest.page(
                    ProxySliceUncachedFileCooldownTest.OLD_WHEEL, "2020-01-01T00:00:00Z"
                )
            )
        ).join();
        final Instant released = Instant.now().minus(Duration.ofDays(2));
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                ProxySliceUncachedFileCooldownTest.OLD_WHEEL, "2020-01-01T00:00:00Z",
                ProxySliceUncachedFileCooldownTest.WHEEL, released.toString()
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("refused", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "judged by the date of the refreshed page",
            this.cooldown.calls(),
            new IsEqual<>(List.of("dated example-pkg 1.0.1 " + released))
        );
        MatcherAssert.assertThat(
            "the page is asked for once",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and the refreshed page is stored",
            new String(
                this.storage.value(ProxySliceUncachedFileCooldownTest.PAGE_KEY).join().asBytes(),
                StandardCharsets.UTF_8
            ),
            new StringContains(ProxySliceUncachedFileCooldownTest.WHEEL)
        );
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
        this.assertNotStored(ProxySliceUncachedFileCooldownTest.WHEEL);
    }

    @Test
    @Timeout(60)
    void datesTheVersionFromTheStoredPageWithoutAskingTheUpstream() throws Exception {
        final Instant released = Instant.now().minus(Duration.ofHours(5));
        this.storage.save(
            ProxySliceUncachedFileCooldownTest.PAGE_KEY,
            new Content.From(
                ProxySliceUncachedFileCooldownTest.page(
                    ProxySliceUncachedFileCooldownTest.WHEEL, released.toString()
                )
            )
        ).join();
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("refused", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "judged by the date of the stored page",
            this.cooldown.calls(),
            new IsEqual<>(List.of("dated example-pkg 1.0.1 " + released))
        );
        MatcherAssert.assertThat(
            "the upstream is not asked for anything",
            this.upstream.requests(), new IsEqual<>(List.of())
        );
    }

    @Test
    @Timeout(60)
    void datesAVersionByItsEarliestFile() throws Exception {
        final Instant first = Instant.now().minus(Duration.ofDays(10));
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                "example_pkg-1.0.1.tar.gz", first.toString(),
                ProxySliceUncachedFileCooldownTest.WHEEL,
                Instant.now().minus(Duration.ofDays(1)).toString()
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat(
            "a wheel added later is as old as the version's first file, as the page"
                + " filter dates the version",
            this.cooldown.calls(),
            new IsEqual<>(List.of("dated example-pkg 1.0.1 " + first))
        );
        MatcherAssert.assertThat(
            "so the version the page shows is served", rsp.status().code(), new IsEqual<>(200)
        );
    }

    @Test
    @Timeout(60)
    void answersNotFoundForAVersionThePageDoesNotList() throws Exception {
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                ProxySliceUncachedFileCooldownTest.OLD_WHEEL, "2020-01-01T00:00:00Z"
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("not found", rsp.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "the reason is the upstream's own not found",
            rsp.headers().values(AnswerReason.HEADER),
            new IsEqual<>(List.of("upstream_status_404"))
        );
        MatcherAssert.assertThat(
            "the not found is not remembered: the page may lag behind the upstream",
            rsp.headers().values(NegativeCache.SKIP_HEADER).isEmpty(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
        this.assertNotStored(ProxySliceUncachedFileCooldownTest.WHEEL);
    }

    @Test
    @Timeout(60)
    void answersNotFoundWhenTheUpstreamHasNoPageOfTheProject() throws Exception {
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("not found", rsp.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "cooldown is not asked", this.cooldown.calls(), new IsEqual<>(List.of())
        );
    }

    @Test
    @Timeout(60)
    void refusesAFileWhileTheUpstreamRefusesThePage() throws Exception {
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> CompletableFuture.completedFuture(ResponseBuilder.forbidden().build())
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        this.assertUnavailable();
    }

    @Test
    @Timeout(60)
    void answersNotFoundWhenTheUpstreamConfirmsAStoredPageWithoutTheVersion()
        throws Exception {
        this.storage.save(
            ProxySliceUncachedFileCooldownTest.PAGE_KEY,
            new Content.From(
                ProxySliceUncachedFileCooldownTest.page(
                    ProxySliceUncachedFileCooldownTest.OLD_WHEEL, "2020-01-01T00:00:00Z"
                )
            )
        ).join();
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> CompletableFuture.completedFuture(
                ResponseBuilder.from(RsStatus.NOT_MODIFIED).build()
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("not found", rsp.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "the page is asked whether it changed, once",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
    }

    @Test
    @Timeout(60)
    void servesACachedFileWhileTheUpstreamIsDown() throws Exception {
        this.storage.save(
            ProxySliceUncachedFileCooldownTest.fileKey(ProxySliceUncachedFileCooldownTest.WHEEL),
            new Content.From("cached".getBytes(StandardCharsets.UTF_8))
        ).join();
        this.upstream.down();
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("served", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "from the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS),
                StandardCharsets.UTF_8),
            new IsEqual<>("cached")
        );
        MatcherAssert.assertThat(
            "without asking the upstream", this.upstream.requests(), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "or cooldown", this.cooldown.calls(), new IsEqual<>(List.of())
        );
    }

    @Test
    @Timeout(60)
    void concurrentMissesOfOneProjectAskForThePageOnce() throws Exception {
        final CompletableFuture<Response> page = new CompletableFuture<>();
        final CountDownLatch asked = new CountDownLatch(1);
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> {
                asked.countDown();
                return page;
            }
        );
        final String other = "example_pkg-1.0.1-cp312-cp312-manylinux_2_17_x86_64.whl";
        final Slice proxy = this.proxy();
        final CompletableFuture<Response> first = proxy.response(
            ProxySliceUncachedFileCooldownTest.line(ProxySliceUncachedFileCooldownTest.WHEEL),
            Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "the page is asked for", asked.await(30, TimeUnit.SECONDS), new IsEqual<>(true)
        );
        final CompletableFuture<Response> second = proxy.response(
            ProxySliceUncachedFileCooldownTest.line(other), Headers.EMPTY, Content.EMPTY
        );
        final Instant released = Instant.now().minus(Duration.ofDays(1));
        page.complete(
            ResponseBuilder.ok().body(
                ProxySliceUncachedFileCooldownTest.page(
                    ProxySliceUncachedFileCooldownTest.WHEEL, released.toString(),
                    other, released.toString()
                )
            ).build()
        );
        MatcherAssert.assertThat(
            "the first file is refused",
            first.get(30, TimeUnit.SECONDS).status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "the second file is refused",
            second.get(30, TimeUnit.SECONDS).status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "the page is asked for once",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE),
            new IsEqual<>(1)
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    void servesAVersionThePageListsAfterItAnsweredNotFound(final boolean cached)
        throws Exception {
        // Without a storage of its own the caching slice remembers a file's
        // 404 in the negative cache, as a group remembers a member's
        final String file = ProxySliceUncachedFileCooldownTest.WHEEL;
        final String old = "2020-01-01T00:00:00Z";
        this.upstream.page(ProxySliceUncachedFileCooldownTest.page(
            ProxySliceUncachedFileCooldownTest.OLD_WHEEL, old
        ));
        this.upstream.file(file);
        final Slice proxy;
        if (cached) {
            proxy = this.proxy();
        } else {
            proxy = this.proxy(Optional.empty());
        }
        MatcherAssert.assertThat(
            "not found while the page does not list the version",
            proxy.response(
                ProxySliceUncachedFileCooldownTest.line(file), Headers.EMPTY, Content.EMPTY
            ).get(30, TimeUnit.SECONDS).status().code(),
            new IsEqual<>(404)
        );
        this.upstream.page(ProxySliceUncachedFileCooldownTest.page(
            ProxySliceUncachedFileCooldownTest.OLD_WHEEL, old, file, old
        ));
        final Response rsp = proxy.response(
            ProxySliceUncachedFileCooldownTest.line(file), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "served once the page lists the version", rsp.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the upstream's file",
            new String(rsp.body().asBytes(), StandardCharsets.UTF_8), new IsEqual<>(file)
        );
    }

    @Test
    @Timeout(60)
    void requestsSharingOnePageRequestLogUnderTheirOwnTrace() throws Exception {
        final CompletableFuture<Response> page = new CompletableFuture<>();
        final CountDownLatch asked = new CountDownLatch(1);
        this.upstream.answer(
            ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
            () -> {
                asked.countDown();
                return page;
            }
        );
        final String other = "example_pkg-1.0.1-cp312-cp312-manylinux_2_17_x86_64.whl";
        final Slice proxy = this.proxy();
        final ExecutorService stale = Executors.newSingleThreadExecutor();
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.pypi")) {
            final CompletableFuture<Response> first = proxy.response(
                ProxySliceUncachedFileCooldownTest.line(ProxySliceUncachedFileCooldownTest.WHEEL),
                ProxySliceUncachedFileCooldownTest.traced("trace-of-the-first"), Content.EMPTY
            );
            MatcherAssert.assertThat(
                "the page is asked for", asked.await(30, TimeUnit.SECONDS), new IsEqual<>(true)
            );
            final CompletableFuture<Response> second = proxy.response(
                ProxySliceUncachedFileCooldownTest.line(other),
                ProxySliceUncachedFileCooldownTest.traced("trace-of-the-second"), Content.EMPTY
            );
            final String released = Instant.now().minus(Duration.ofDays(1)).toString();
            // The upstream answers on a pooled thread that still holds the
            // context of an unrelated request
            stale.submit(
                () -> {
                    ThreadContext.put(EcsMdc.TRACE_ID, "trace-of-another-request");
                    page.complete(
                        ResponseBuilder.ok().body(
                            ProxySliceUncachedFileCooldownTest.page(
                                ProxySliceUncachedFileCooldownTest.WHEEL, released,
                                other, released
                            )
                        ).build()
                    );
                }
            ).get(30, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                "the first file is refused",
                first.get(30, TimeUnit.SECONDS).status().code(), new IsEqual<>(403)
            );
            MatcherAssert.assertThat(
                "the second file is refused",
                second.get(30, TimeUnit.SECONDS).status().code(), new IsEqual<>(403)
            );
            MatcherAssert.assertThat(
                "each refusal is logged under the trace of its own request",
                logs.action("cooldown_evaluation").stream()
                    .filter(rec -> "Artifact BLOCKED by cooldown".equals(rec.get("message")))
                    .map(rec -> String.valueOf(rec.get(EcsMdc.TRACE_ID)))
                    .sorted()
                    .collect(Collectors.toList()),
                new IsEqual<>(List.of("trace-of-the-first", "trace-of-the-second"))
            );
        } finally {
            stale.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void refusesAFileWhoseDatedEvaluationFails() throws Exception {
        this.cooldown.breakDown();
        this.upstream.page(
            ProxySliceUncachedFileCooldownTest.page(
                ProxySliceUncachedFileCooldownTest.WHEEL, "2020-01-01T00:00:00Z"
            )
        );
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        this.assertUnavailable();
    }

    @Test
    @Timeout(60)
    void doesNotAskForThePageWhereCooldownDoesNotApply() throws Exception {
        this.cooldown = new WindowCooldown(false);
        this.upstream.file(ProxySliceUncachedFileCooldownTest.WHEEL);
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("served", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "the page is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE),
            new IsEqual<>(0)
        );
    }

    @Test
    @Timeout(60)
    void judgesAFileNameThePageFilterCannotReadAsBefore() throws Exception {
        final String egg = "example_pkg-1.0.1-py3.12.egg";
        this.upstream.file(egg);
        final Response rsp = this.get(egg);
        MatcherAssert.assertThat("served", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "judged without a date, as before",
            this.cooldown.calls(), new IsEqual<>(List.of("undated example-pkg 1.0.1"))
        );
        MatcherAssert.assertThat(
            "the page is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE),
            new IsEqual<>(0)
        );
    }

    /**
     * The file is refused as one cooldown cannot check, without being asked
     * for or stored.
     * @throws Exception On failure
     */
    private void assertUnavailable() throws Exception {
        final Response rsp = this.get(ProxySliceUncachedFileCooldownTest.WHEEL);
        MatcherAssert.assertThat("refused", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "as a version cooldown cannot check",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "with a time to retry", rsp.headers().values("Retry-After").isEmpty(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the file is not asked for",
            this.upstream.asked(ProxySliceUncachedFileCooldownTest.DIR
                + ProxySliceUncachedFileCooldownTest.WHEEL),
            new IsEqual<>(0)
        );
        this.assertNotStored(ProxySliceUncachedFileCooldownTest.WHEEL);
    }

    /**
     * Ask the proxy for a file.
     * @param file File name
     * @return Answer
     * @throws Exception On failure or timeout
     */
    private Response get(final String file) throws Exception {
        return this.proxy().response(
            ProxySliceUncachedFileCooldownTest.line(file), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
    }

    /**
     * The proxy under test, as the server builds it.
     * @return Proxy
     */
    private Slice proxy() {
        return this.proxy(Optional.of(this.storage));
    }

    /**
     * The proxy under test.
     * @param cache Storage of the caching slice
     * @return Proxy
     */
    private Slice proxy(final Optional<Storage> cache) {
        final String name = "pypi_uncached_"
            + ProxySliceUncachedFileCooldownTest.REPOS.incrementAndGet();
        return new CachedPyProxySlice(
            new PyProxySlice(
                this.upstream, URI.create("https://pypi.example/simple"),
                Authenticator.ANONYMOUS, this.storage, Optional.of(this.events),
                name, "pypi-proxy", this.cooldown
            ),
            cache, Duration.ofHours(24), true,
            name, "https://pypi.example/simple", "pypi-proxy"
        );
    }

    /**
     * The file is not stored. A write would come from a callback after the
     * answer: one that should not exist gets the time to show itself.
     * @param file File name
     * @throws InterruptedException When interrupted
     */
    private void assertNotStored(final String file) throws InterruptedException {
        for (int idx = 0; idx < 20; idx += 1) {
            MatcherAssert.assertThat(
                "the file is not stored",
                this.storage.exists(ProxySliceUncachedFileCooldownTest.fileKey(file)).join(),
                new IsEqual<>(false)
            );
            TimeUnit.MILLISECONDS.sleep(15L);
        }
    }

    /**
     * Wait until a key is stored. The save follows the stream: it is waited
     * for, not timed.
     * @param key Storage key
     * @throws InterruptedException When interrupted
     */
    private void awaitStored(final Key key) throws InterruptedException {
        for (int idx = 0; idx < 400 && !this.storage.exists(key).join(); idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
    }

    /**
     * Headers of a request with its own trace id.
     * @param trace Trace id
     * @return Headers
     */
    private static Headers traced(final String trace) {
        return new Headers().add(EcsLoggingSlice.CTX_TRACE_ID_HEADER, trace);
    }

    /**
     * Request line of a file.
     * @param file File name
     * @return Request line
     */
    private static RequestLine line(final String file) {
        return new RequestLine(RqMethod.GET, ProxySliceUncachedFileCooldownTest.DIR + file);
    }

    /**
     * Storage key of a file.
     * @param file File name
     * @return Key
     */
    private static Key fileKey(final String file) {
        return new Key.From((ProxySliceUncachedFileCooldownTest.DIR + file).substring(1));
    }

    /**
     * PEP 691 project page of the upstream.
     * @param files File names, each followed by its upload time (null for none)
     * @return Document
     */
    private static byte[] page(final String... files) {
        final StringBuilder doc = new StringBuilder(
            "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"example-pkg\",\"files\":["
        );
        for (int idx = 0; idx < files.length; idx += 2) {
            if (idx > 0) {
                doc.append(',');
            }
            doc.append("{\"filename\":\"").append(files[idx])
                .append("\",\"url\":\"https://files.example")
                .append(ProxySliceUncachedFileCooldownTest.DIR).append(files[idx])
                .append("\",\"hashes\":{}");
            if (files[idx + 1] != null) {
                doc.append(",\"upload-time\":\"").append(files[idx + 1]).append('"');
            }
            doc.append('}');
        }
        doc.append("]}");
        return doc.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Cooldown with a window of seven days, which records what it was asked:
     * a version with a date inside the window is blocked, a version without
     * a date is allowed.
     */
    private static final class WindowCooldown implements CooldownService {

        /**
         * Whether cooldown applies.
         */
        private final boolean on;

        /**
         * Evaluations, as {@code dated <artifact> <version> <date>} or
         * {@code undated <artifact> <version>}.
         */
        private final Queue<String> evaluations = new ConcurrentLinkedQueue<>();

        /**
         * Whether an evaluation with a date fails.
         */
        private volatile boolean broken;

        /**
         * Ctor.
         * @param on Whether cooldown applies
         */
        WindowCooldown(final boolean on) {
            this.on = on;
        }

        @Override
        public boolean applies(final CooldownRequest request) {
            return this.on;
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return ProxySliceUncachedFileCooldownTest.WINDOW;
        }

        /**
         * Make every evaluation with a date fail from now on.
         */
        void breakDown() {
            this.broken = true;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.evaluations.add(
                String.format("undated %s %s", request.artifact(), request.version())
            );
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            this.evaluations.add(
                String.format(
                    "dated %s %s %s", request.artifact(), request.version(),
                    date.map(Instant::toString).orElse("none")
                )
            );
            if (this.broken) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException("cooldown database is down")
                );
            }
            final CooldownResult res;
            if (date.isPresent()
                && date.get().plus(ProxySliceUncachedFileCooldownTest.WINDOW)
                    .isAfter(Instant.now())) {
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE, Instant.now(),
                        date.get().plus(ProxySliceUncachedFileCooldownTest.WINDOW), List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return CompletableFuture.completedFuture(res);
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }

        /**
         * What cooldown was asked.
         * @return Evaluations
         */
        List<String> calls() {
            return List.copyOf(this.evaluations);
        }
    }

    /**
     * Upstream that answers each path as it was told, whatever the host,
     * 404 for any other path, and records the paths asked for.
     */
    private static final class FakeUpstream implements ClientSlices {

        /**
         * Answers by path.
         */
        private final Map<String, Supplier<CompletableFuture<Response>>> answers =
            new ConcurrentHashMap<>();

        /**
         * Paths asked for, in order.
         */
        private final Queue<String> paths = new ConcurrentLinkedQueue<>();

        /**
         * Whether every request fails.
         */
        private volatile boolean broken;

        @Override
        public Slice http(final String host) {
            return this.slice();
        }

        @Override
        public Slice http(final String host, final int port) {
            return this.slice();
        }

        @Override
        public Slice https(final String host) {
            return this.slice();
        }

        @Override
        public Slice https(final String host, final int port) {
            return this.slice();
        }

        /**
         * Answer a path.
         * @param path Path at the upstream
         * @param answer Answer
         */
        void answer(final String path, final Supplier<CompletableFuture<Response>> answer) {
            this.answers.put(path, answer);
        }

        /**
         * Serve the project page.
         * @param body Page
         */
        void page(final byte[] body) {
            this.answer(
                ProxySliceUncachedFileCooldownTest.UPSTREAM_PAGE,
                () -> CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .header("Content-Type", "application/vnd.pypi.simple.v1+json")
                        .body(body)
                        .build()
                )
            );
        }

        /**
         * Serve a file, its name as its bytes.
         * @param file File name
         */
        void file(final String file) {
            this.answer(
                ProxySliceUncachedFileCooldownTest.DIR + file,
                () -> CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body(file.getBytes(StandardCharsets.UTF_8)).build()
                )
            );
        }

        /**
         * Fail every request from now on.
         */
        void down() {
            this.broken = true;
        }

        /**
         * How often a path was asked for.
         * @param path Path at the upstream
         * @return Number of requests
         */
        int asked(final String path) {
            return (int) this.paths.stream().filter(path::equals).count();
        }

        /**
         * Paths asked for, checksum files left out.
         * @return Paths
         */
        List<String> requests() {
            return this.paths.stream()
                .filter(path -> !path.matches(".*\\.(sha256|md5|sha512)$"))
                .collect(Collectors.toList());
        }

        private Slice slice() {
            return (line, headers, body) -> {
                final String path = line.uri().getPath();
                this.paths.add(path);
                final CompletableFuture<Response> res;
                if (this.broken) {
                    res = CompletableFuture.failedFuture(new ConnectException("upstream down"));
                } else {
                    res = this.answers.getOrDefault(
                        path,
                        () -> CompletableFuture.completedFuture(ResponseBuilder.notFound().build())
                    ).get();
                }
                return res;
            };
        }
    }
}
