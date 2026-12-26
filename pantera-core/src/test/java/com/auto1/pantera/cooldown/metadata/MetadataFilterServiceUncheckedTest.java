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
package com.auto1.pantera.cooldown.metadata;

import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.PublishDateRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A metadata list while cooldown cannot check its versions decides by the
 * release date alone: a version released before the window stays, one
 * inside it is hidden, one whose date lookup failed is hidden, one with no
 * date at all stays.
 *
 * @since 2.2.21
 */
final class MetadataFilterServiceUncheckedTest {

    /**
     * Cooldown window.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Registry before the test.
     */
    private PublishDateRegistry before;

    @BeforeEach
    void keep() {
        this.before = PublishDateRegistries.instance();
        PublishDateRegistries.installDefault(
            (type, name, version) -> "4.0.0".equals(version)
                ? CompletableFuture.failedFuture(new IllegalStateException("source down"))
                : CompletableFuture.completedFuture(Optional.empty())
        );
    }

    @AfterEach
    void restore() {
        PublishDateRegistries.installDefault(this.before);
    }

    @Test
    void decidesByDateWhenCooldownCannotCheck() throws Exception {
        final Unchecked cooldown = new Unchecked();
        final Filter filter = new Filter();
        final byte[] out = MetadataFilterServiceUncheckedTest.service(cooldown).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            new Parser(
                List.of("1.0.0", "2.0.0", "3.0.0", "4.0.0"),
                Map.of(
                    "1.0.0", Instant.now().minus(Duration.ofDays(30)),
                    "2.0.0", Instant.now().minus(Duration.ofDays(1))
                )
            ),
            filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(
            "young and failed-date versions hidden",
            filter.hidden, new IsEqual<>(Set.of("2.0.0", "4.0.0"))
        );
        MatcherAssert.assertThat(
            "old and undated versions kept",
            new String(out, StandardCharsets.UTF_8), new IsEqual<>("1.0.0,3.0.0")
        );
        MatcherAssert.assertThat(
            "nothing marked all-blocked", cooldown.marked.get(), new IsEqual<>(0)
        );
    }

    @Test
    void failedDateIsJudgedBeyondTheEvaluationLimit() throws Exception {
        final List<String> versions = new java.util.ArrayList<>();
        final Map<String, Instant> dates = new java.util.HashMap<>();
        for (int idx = 0; idx < 60; idx += 1) {
            final String version = "5." + idx + ".0";
            versions.add(version);
            dates.put(version, Instant.now().minus(Duration.ofHours(idx + 1L)));
        }
        versions.add("1.0.0");
        dates.put("1.0.0", Instant.now().minus(Duration.ofDays(30)));
        versions.add("4.0.0");
        final Filter filter = new Filter();
        MetadataFilterServiceUncheckedTest.service(new Unchecked()).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            new Parser(versions, dates), filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(filter.hidden.contains("4.0.0"), new IsEqual<>(true));
    }

    @Test
    void failedDateIsHiddenWithoutAskingCooldown() throws Exception {
        // Cooldown works and would allow everything; the date of 4.0.0
        // could not be looked up. The list cannot check 4.0.0: it is hidden
        // without an evaluation (which would read "no date" from the table
        // and allow it), and the list is kept briefly only.
        final Allowing cooldown = new Allowing();
        final Filter filter = new Filter();
        final Capturing cache = new Capturing();
        final byte[] out = new MetadataFilterService(
            cooldown,
            new CooldownSettings(true, MetadataFilterServiceUncheckedTest.WINDOW),
            new CooldownCache(), cache, ForkJoinPool.commonPool(), 50
        ).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            new Parser(
                List.of("1.0.0", "2.0.0", "3.0.0", "4.0.0"),
                Map.of(
                    "1.0.0", Instant.now().minus(Duration.ofDays(30)),
                    "2.0.0", Instant.now().minus(Duration.ofDays(1))
                )
            ),
            filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(
            "the failed-date version is hidden",
            filter.hidden, new IsEqual<>(Set.of("4.0.0"))
        );
        MatcherAssert.assertThat(
            "the others are kept",
            new String(out, StandardCharsets.UTF_8), new IsEqual<>("1.0.0,2.0.0,3.0.0")
        );
        MatcherAssert.assertThat(
            "cooldown is not asked about the failed-date version",
            cooldown.asked.contains("4.0.0"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the list is kept only until cooldown may check again",
            cache.entry.earliestBlockedUntil().orElseThrow().isAfter(
                Instant.now().plusSeconds(CooldownVerdicts.RETRY_AFTER)
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void failedDateVersionReleasedByAnAdministratorStaysListed() throws Exception {
        // 4.0.0 has a block row that an administrator released: its row is
        // the verdict, as on a download, and no date is needed for it.
        final Filter filter = new Filter();
        final Allowing cooldown = new Allowing(
            CompletableFuture.completedFuture(Optional.of(CooldownResult.allowed()))
        );
        final byte[] out = MetadataFilterServiceUncheckedTest.service(cooldown).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            MetadataFilterServiceUncheckedTest.failedDateList(), filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(
            "the released version stays",
            new String(out, StandardCharsets.UTF_8), new IsEqual<>("1.0.0,3.0.0,4.0.0")
        );
        MatcherAssert.assertThat(
            "only its block row was asked for, never a verdict without a date",
            cooldown.asked.contains("4.0.0"), new IsEqual<>(false)
        );
    }

    @Test
    void failedDateVersionWithAnActiveBlockIsHiddenAsBlocked() throws Exception {
        final Filter filter = new Filter();
        final Capturing cache = new Capturing();
        final Instant until = Instant.now().plus(Duration.ofDays(3));
        new MetadataFilterService(
            new Allowing(
                CompletableFuture.completedFuture(
                    Optional.of(
                        CooldownResult.blocked(
                            new CooldownBlock(
                                "npm-proxy", "npm", "left-pad", "4.0.0",
                                com.auto1.pantera.cooldown.api.CooldownReason.FRESH_RELEASE,
                                Instant.now(), until, List.of()
                            )
                        )
                    )
                )
            ),
            new CooldownSettings(true, MetadataFilterServiceUncheckedTest.WINDOW),
            new CooldownCache(), cache, ForkJoinPool.commonPool(), 50
        ).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            MetadataFilterServiceUncheckedTest.failedDateList(), filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(filter.hidden, new IsEqual<>(Set.of("4.0.0")));
        MatcherAssert.assertThat(
            "a verdict: the list is kept until the block ends",
            cache.entry.earliestBlockedUntil(), new IsEqual<>(Optional.of(until))
        );
    }

    @Test
    void failedDateVersionWhoseRowCannotBeReadIsHidden() throws Exception {
        final Filter filter = new Filter();
        final Capturing cache = new Capturing();
        new MetadataFilterService(
            new Allowing(CompletableFuture.failedFuture(new IllegalStateException("db down"))),
            new CooldownSettings(true, MetadataFilterServiceUncheckedTest.WINDOW),
            new CooldownCache(), cache, ForkJoinPool.commonPool(), 50
        ).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            MetadataFilterServiceUncheckedTest.failedDateList(), filter, new Rewriter()
        ).get();
        MatcherAssert.assertThat(filter.hidden, new IsEqual<>(Set.of("4.0.0")));
        MatcherAssert.assertThat(
            "unchecked: kept briefly",
            cache.entry.earliestBlockedUntil().orElseThrow().isAfter(
                Instant.now().plusSeconds(CooldownVerdicts.RETRY_AFTER)
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void failedDateLookupIsToldToCooldown() throws Exception {
        // The date backfill of the list could not look 4.0.0 up. Cooldown is
        // told, so a failed read of the publish-date table counts against its
        // circuit breaker as its own lookups do.
        final Allowing cooldown = new Allowing();
        MetadataFilterServiceUncheckedTest.service(cooldown).filterMetadata(
            "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
            MetadataFilterServiceUncheckedTest.failedDateList(), new Filter(), new Rewriter()
        ).get();
        MatcherAssert.assertThat(
            "told of the failed lookup of 4.0.0 only",
            cooldown.told, new IsEqual<>(List.of("npm-proxy npm left-pad 4.0.0"))
        );
        MatcherAssert.assertThat(
            "with the failure of the lookup",
            cooldown.failures.get(0).getMessage(), new IsEqual<>("source down")
        );
    }

    @Test
    void allHiddenWhileCooldownCannotCheckSaysSo() {
        final java.util.concurrent.CompletionException err = org.junit.jupiter.api.Assertions
            .assertThrows(
                java.util.concurrent.CompletionException.class,
                () -> MetadataFilterServiceUncheckedTest.service(new Unchecked()).filterMetadata(
                    "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
                    new Parser(
                        List.of("2.0.0"), Map.of("2.0.0", Instant.now().minus(Duration.ofDays(1)))
                    ),
                    new Filter(), new Rewriter()
                ).join()
            );
        MatcherAssert.assertThat(
            ((AllVersionsBlockedException) err.getCause()).unchecked(), new IsEqual<>(true)
        );
    }

    @Test
    void filtersByReleaseDatesAlone() throws Exception {
        final Filter filter = new Filter();
        final byte[] out = MetadataFilterServiceUncheckedTest.service(new Unchecked())
            .filterByReleaseDates(
                "npm-proxy", "npm", "left-pad", "raw".getBytes(StandardCharsets.UTF_8),
                new Parser(
                    List.of("1.0.0", "2.0.0", "3.0.0"),
                    Map.of(
                        "1.0.0", Instant.now().minus(Duration.ofDays(30)),
                        "2.0.0", Instant.now().minus(Duration.ofDays(1))
                    )
                ),
                filter, new Rewriter()
            ).get();
        MatcherAssert.assertThat(
            "old and undated kept, young hidden",
            new String(out, StandardCharsets.UTF_8), new IsEqual<>("1.0.0,3.0.0")
        );
        MatcherAssert.assertThat(
            "cooldown was not asked", filter.hidden, new IsEqual<>(Set.of("2.0.0"))
        );
    }

    /**
     * 1.0.0 old, 3.0.0 without a date, 4.0.0 whose date lookup fails.
     * @return Parser
     */
    private static Parser failedDateList() {
        return new Parser(
            List.of("1.0.0", "3.0.0", "4.0.0"),
            Map.of("1.0.0", Instant.now().minus(Duration.ofDays(30)))
        );
    }

    private static MetadataFilterService service(final CooldownService cooldown) {
        return new MetadataFilterService(
            cooldown,
            new CooldownSettings(true, MetadataFilterServiceUncheckedTest.WINDOW),
            new CooldownCache(),
            new FilteredMetadataCache(),
            ForkJoinPool.commonPool(),
            50
        );
    }

    /**
     * Cooldown that cannot check anything.
     */
    private static final class Unchecked implements CooldownService {

        /**
         * Packages marked all-blocked.
         */
        private final AtomicInteger marked = new AtomicInteger();

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return MetadataFilterServiceUncheckedTest.WINDOW;
        }

        @Override
        public void markAllBlocked(final String type, final String name, final String pkg) {
            this.marked.incrementAndGet();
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
    }

    /**
     * Cooldown that allows every version it is asked about.
     */
    private static final class Allowing implements CooldownService {

        /**
         * Versions asked about.
         */
        private final Set<String> asked = java.util.concurrent.ConcurrentHashMap.newKeySet();

        /**
         * What the block row of a version says.
         */
        private final CompletableFuture<Optional<CooldownResult>> row;

        /**
         * Failed date lookups cooldown was told of: type, repository,
         * artifact and version.
         */
        private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

        /**
         * Their failures, past completion wrappers.
         */
        private final List<Throwable> failures =
            new java.util.concurrent.CopyOnWriteArrayList<>();

        Allowing() {
            this(CompletableFuture.completedFuture(Optional.empty()));
        }

        Allowing(final CompletableFuture<Optional<CooldownResult>> row) {
            this.row = row;
        }

        @Override
        public CompletableFuture<Optional<CooldownResult>> storedVerdict(
            final CooldownRequest request
        ) {
            return this.row;
        }

        @Override
        public void releaseDateFailed(final CooldownRequest request, final Throwable error) {
            this.told.add(
                String.join(
                    " ", request.repoType(), request.repoName(), request.artifact(),
                    request.version()
                )
            );
            Throwable cause = error;
            while (cause instanceof java.util.concurrent.CompletionException
                && cause.getCause() != null) {
                cause = cause.getCause();
            }
            this.failures.add(cause);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.asked.add(request.version());
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            this.asked.add(request.version());
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return MetadataFilterServiceUncheckedTest.WINDOW;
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
    }

    /**
     * Filtered-metadata cache that keeps the last entry it computed.
     */
    private static final class Capturing extends FilteredMetadataCache {

        /**
         * Last computed entry.
         */
        private volatile FilteredMetadataCache.CacheEntry entry;

        @Override
        public CompletableFuture<FilteredMetadataCache.CacheEntry> getEntry(
            final String type, final String name, final String variant, final String pkg,
            final java.util.function.Supplier<CompletableFuture<FilteredMetadataCache.CacheEntry>>
                loader
        ) {
            return super.getEntry(
                type, name, variant, pkg,
                () -> loader.get().thenApply(
                    computed -> {
                        this.entry = computed;
                        return computed;
                    }
                )
            );
        }
    }

    /**
     * Parser of a fixed list with inline dates for some versions.
     */
    private static final class Parser implements MetadataParser<List<String>> {

        /**
         * Versions.
         */
        private final List<String> versions;

        /**
         * Inline release dates.
         */
        private final Map<String, Instant> dates;

        Parser(final List<String> versions, final Map<String, Instant> dates) {
            this.versions = versions;
            this.dates = dates;
        }

        @Override
        public List<String> parse(final byte[] bytes) {
            return this.versions;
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
        public String contentType() {
            return "application/json";
        }
    }

    /**
     * Filter that remembers what it hid.
     */
    private static final class Filter implements MetadataFilter<List<String>> {

        /**
         * Hidden versions.
         */
        private Set<String> hidden = new HashSet<>();

        @Override
        public List<String> filter(final List<String> metadata, final Set<String> blocked) {
            this.hidden = new HashSet<>(blocked);
            return metadata.stream().filter(ver -> !blocked.contains(ver)).toList();
        }

        @Override
        public List<String> updateLatest(final List<String> metadata, final String latest) {
            return metadata;
        }
    }

    /**
     * Comma-joined versions.
     */
    private static final class Rewriter implements MetadataRewriter<List<String>> {

        @Override
        public byte[] rewrite(final List<String> metadata) {
            return String.join(",", metadata).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String contentType() {
            return "application/json";
        }
    }
}
