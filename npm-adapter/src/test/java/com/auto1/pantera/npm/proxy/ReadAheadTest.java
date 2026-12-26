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
package com.auto1.pantera.npm.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.npm.misc.PackumentDecision;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ReadAhead}.
 *
 * @since 2.2.21
 */
final class ReadAheadTest {

    /**
     * Stored packuments: a@1 needs b@^1; b@1 needs x, b@2 (latest) needs y;
     * x needs z.
     */
    private static final Map<String, String> DOCS = Map.of(
        "a", ReadAheadTest.doc("1.0.0", Map.of("1.0.0", "\"b\":\"^1.0.0\"")),
        "b", ReadAheadTest.doc("2.0.0", Map.of("1.0.0", "\"x\":\"*\"", "2.0.0", "\"y\":\"*\"")),
        "x", ReadAheadTest.doc("1.0.0", Map.of("1.0.0", "\"z\":\"^1\"")),
        "z", ReadAheadTest.doc("1.0.0", Map.of())
    );

    /**
     * Fake clock, nanoseconds.
     */
    private final AtomicLong clock = new AtomicLong(1_000_000_000L);

    /**
     * Names fetched, in order.
     */
    private final List<String> fetched = Collections.synchronizedList(new ArrayList<>());

    /**
     * Answers of the fake fetch, by name; absent: completes FETCHED.
     */
    private final Map<String, CompletableFuture<ReadAhead.Outcome>> answers = new HashMap<>();

    /**
     * Outcomes recorded.
     */
    private final List<String> outcomes = Collections.synchronizedList(new ArrayList<>());

    /**
     * Delayed drains not run yet.
     */
    private final List<Runnable> later = new ArrayList<>();

    /**
     * Documents opened.
     */
    private final AtomicInteger opened = new AtomicInteger();

    @AfterEach
    void clearProperties() {
        System.clearProperty("pantera.npm.read.ahead");
        System.clearProperty("pantera.npm.read.ahead.concurrency");
        System.clearProperty("pantera.npm.read.ahead.rate");
    }

    @Test
    void fetchesEachPackageOnce() {
        final ReadAhead ahead = this.ahead(4, 100);
        ahead.request(List.of("a", "b"));
        ahead.request(List.of("b", "c", "a"));
        MatcherAssert.assertThat(this.fetched, new IsEqual<>(List.of("a", "b", "c")));
    }

    @Test
    void keepsAtMostTheCapInFlight() {
        final ReadAhead ahead = this.ahead(2, 100);
        this.held("a", "b", "c", "d");
        ahead.request(List.of("a", "b", "c", "d"));
        MatcherAssert.assertThat("two at once", this.fetched, new IsEqual<>(List.of("a", "b")));
        this.answers.get("a").complete(ReadAhead.Outcome.FETCHED);
        MatcherAssert.assertThat(
            "the next starts when one ends", this.fetched, new IsEqual<>(List.of("a", "b", "c"))
        );
    }

    @Test
    void holdsBackWhatTheRateDoesNotAllow() {
        final ReadAhead ahead = this.ahead(10, 2);
        ahead.request(List.of("a", "b", "c", "d"));
        MatcherAssert.assertThat("a burst of one second", this.fetched, new IsEqual<>(List.of("a", "b")));
        this.runLater();
        MatcherAssert.assertThat("no new token yet", this.fetched.size(), new IsEqual<>(2));
        this.clock.addAndGet(Duration.ofMillis(500).toNanos());
        this.runLater();
        MatcherAssert.assertThat(
            "one token per half second", this.fetched, new IsEqual<>(List.of("a", "b", "c"))
        );
    }

    @Test
    void fetchesNothingWhenSwitchedOff() {
        System.setProperty("pantera.npm.read.ahead", "false");
        final ReadAhead ahead = this.ahead(ReadAhead.Settings.fromEnv("repo", this.outcomes::add));
        ahead.request(List.of("a"));
        ahead.served("a");
        ahead.served(
            "b",
            new PackumentDecision(
                "{\"dist-tags\":{\"latest\":\"1.0.0\"},\"versions\":{\"1.0.0\":{}}}"
                    .getBytes(StandardCharsets.UTF_8)
            )
        );
        MatcherAssert.assertThat("nothing fetched", this.fetched, new IsEqual<>(List.of()));
        MatcherAssert.assertThat("no document read", this.opened.get(), new IsEqual<>(0));
    }

    @Test
    void readsItsLimitsFromTheEnvironment() {
        System.setProperty("pantera.npm.read.ahead.concurrency", "3");
        System.setProperty("pantera.npm.read.ahead.rate", "40");
        final ReadAhead.Settings settings = ReadAhead.Settings.fromEnv("repo", name -> { });
        MatcherAssert.assertThat("on by default", settings.enabled(), new IsEqual<>(true));
        MatcherAssert.assertThat("concurrency", settings.concurrency(), new IsEqual<>(3));
        MatcherAssert.assertThat("rate", settings.perSecond(), new IsEqual<>(40));
    }

    @Test
    void keepsTheDefaultForALimitBelowOne() {
        System.setProperty("pantera.npm.read.ahead.concurrency", "0");
        System.setProperty("pantera.npm.read.ahead.rate", "-5");
        final ReadAhead.Settings settings = ReadAhead.Settings.fromEnv("repo", name -> { });
        MatcherAssert.assertThat(
            "concurrency", settings.concurrency(), new IsEqual<>(ReadAhead.Settings.CONCURRENCY)
        );
        MatcherAssert.assertThat("rate", settings.perSecond(), new IsEqual<>(ReadAhead.Settings.RATE));
    }

    @Test
    void pausesAfterAFailedFetch() {
        final ReadAhead ahead = this.ahead(4, 100);
        this.answers.put("a", CompletableFuture.failedFuture(new IllegalStateException("429")));
        ahead.request(List.of("a"));
        ahead.request(List.of("b"));
        MatcherAssert.assertThat("paused", this.fetched, new IsEqual<>(List.of("a")));
        this.clock.addAndGet(ReadAhead.PAUSE.toNanos());
        ahead.request(List.of("b"));
        MatcherAssert.assertThat(
            "a package skipped while paused is fetched later",
            this.fetched, new IsEqual<>(List.of("a", "b"))
        );
        MatcherAssert.assertThat(
            "outcomes", this.outcomes, new IsEqual<>(List.of("failed", "skipped", "fetched"))
        );
    }

    @Test
    void skipsWhatTheQueueCannotHold() {
        final ReadAhead ahead = this.ahead(1, 100_000);
        final List<String> names = IntStream.range(0, ReadAhead.QUEUE + 2)
            .mapToObj(idx -> "p" + idx)
            .collect(Collectors.toList());
        this.held(names.get(0));
        ahead.request(names);
        MatcherAssert.assertThat(
            "one in flight, the queue full, one skipped",
            this.outcomes, new IsEqual<>(List.of("skipped"))
        );
    }

    @Test
    void countsEachOutcome() {
        final ReadAhead ahead = this.ahead(4, 100);
        this.answers.put("a", CompletableFuture.completedFuture(ReadAhead.Outcome.FETCHED));
        this.answers.put("b", CompletableFuture.completedFuture(ReadAhead.Outcome.STORED));
        this.answers.put("c", CompletableFuture.completedFuture(ReadAhead.Outcome.NOT_FOUND));
        ahead.request(List.of("a", "b", "c"));
        MatcherAssert.assertThat(
            this.outcomes, new IsEqual<>(List.of("fetched", "stored", "not_found"))
        );
    }

    @Test
    void readsAheadTwoLevelsFollowingTheRangeAsked() {
        this.ahead(4, 100).served("a");
        MatcherAssert.assertThat(
            "b, then what b@1 (the version ^1 installs) depends on; nothing deeper",
            this.fetched, new IsEqual<>(List.of("b", "x"))
        );
    }

    @Test
    void aServedPackageReadsAheadTheVersionItsRangeInstalls() {
        final ReadAhead ahead = this.ahead(4, 100);
        ahead.served("a");
        ahead.served("b");
        MatcherAssert.assertThat(
            "b@1 again, one level further down; never b@2 (latest)",
            this.fetched, new IsEqual<>(List.of("b", "x", "z"))
        );
    }

    @Test
    void withCooldownReadsAheadTheLatestCooldownAllows() {
        this.ahead(4, 100).served(
            "b",
            new PackumentDecision(
                "{\"dist-tags\":{\"latest\":\"1.0.0\"},\"versions\":{\"1.0.0\":{}}}"
                    .getBytes(StandardCharsets.UTF_8)
            )
        );
        MatcherAssert.assertThat(this.fetched, new IsEqual<>(List.of("x", "z")));
    }

    @Test
    void aRepeatedServeReadsNothing() {
        final ReadAhead ahead = this.ahead(4, 100);
        ahead.served("a");
        final int opened = this.opened.get();
        ahead.served("a");
        MatcherAssert.assertThat(this.opened.get(), new IsEqual<>(opened));
    }

    @Test
    void readsNothingAheadForADocumentItCannotRead() {
        final ReadAhead ahead = new ReadAhead(
            this.settings(4, 100),
            this::fetch,
            name -> CompletableFuture.completedFuture(
                Optional.of(new Content.From("{\"versions\":".getBytes(StandardCharsets.UTF_8)))
            ),
            Runnable::run,
            this.clock::get,
            (nanos, task) -> this.later.add(task)
        );
        ahead.served("a");
        ahead.served("gone-from-storage");
        MatcherAssert.assertThat(this.fetched, new IsEqual<>(List.of()));
    }

    private ReadAhead ahead(final int concurrency, final int rate) {
        return this.ahead(this.settings(concurrency, rate));
    }

    private ReadAhead.Settings settings(final int concurrency, final int rate) {
        return new ReadAhead.Settings(true, concurrency, rate, "repo", this.outcomes::add);
    }

    private ReadAhead ahead(final ReadAhead.Settings settings) {
        return new ReadAhead(
            settings,
            this::fetch,
            name -> {
                this.opened.incrementAndGet();
                return CompletableFuture.completedFuture(
                    Optional.ofNullable(ReadAheadTest.DOCS.get(name)).map(
                        doc -> new Content.From(doc.getBytes(StandardCharsets.UTF_8))
                    )
                );
            },
            Runnable::run,
            this.clock::get,
            (nanos, task) -> this.later.add(task)
        );
    }

    private CompletableFuture<ReadAhead.Outcome> fetch(final String name) {
        this.fetched.add(name);
        return this.answers.getOrDefault(
            name, CompletableFuture.completedFuture(ReadAhead.Outcome.FETCHED)
        );
    }

    private static String doc(final String latest, final Map<String, String> deps) {
        final StringBuilder versions = new StringBuilder();
        final java.util.TreeSet<String> all = new java.util.TreeSet<>(deps.keySet());
        all.add(latest);
        for (final String version : all) {
            if (versions.length() > 0) {
                versions.append(',');
            }
            versions.append('"').append(version).append("\":{\"dependencies\":{")
                .append(deps.getOrDefault(version, "")).append("}}");
        }
        return "{\"dist-tags\":{\"latest\":\"" + latest + "\"},\"versions\":{" + versions + "}}";
    }

    private void held(final String... names) {
        for (final String name : names) {
            this.answers.put(name, new CompletableFuture<>());
        }
    }

    private void runLater() {
        final List<Runnable> due = new ArrayList<>(this.later);
        this.later.clear();
        due.forEach(Runnable::run);
    }
}
