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
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.npm.misc.PackumentDecision;
import com.auto1.pantera.npm.misc.PackumentDependencies;
import com.auto1.pantera.npm.misc.PackumentSkeleton;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Packument read-ahead of an npm proxy: when a packument is served, the
 * packuments its dependencies name are fetched in the background, and the
 * packuments theirs name, so they are stored by the time the client asks
 * for them.
 *
 * <p>Each package is followed at the version an npm client installs for
 * the range its parent asked ({@link PackumentDecision#select}); a package
 * no parent has named yet (one the client asked for first) at the
 * {@code latest} cooldown serves, or the stored {@code latest} without
 * cooldown. Read-ahead goes {@link #DEPTH} levels below a served packument
 * and keeps that lead as the client goes down the tree. Only packuments that
 * are not stored are fetched, never a tarball, and a fetch a client request
 * is already making is shared with it ({@link NpmProxy#prefetch}). Each
 * package version is expanded at most once an hour at each depth, and each
 * package fetched at most once an hour. Fetches are capped in number at once
 * and per second, wait in a bounded queue, and stop for {@link #PAUSE} after
 * a failed fetch (an upstream 429 or outage), so read-ahead never adds to an
 * upstream's pushback. Cooldown is unchanged: what is read ahead is only
 * stored, and filtered when it is served.</p>
 *
 * @since 2.2.21
 */
public final class ReadAhead {

    /**
     * Most packages waiting to be fetched; more are skipped.
     */
    static final int QUEUE = 2048;

    /**
     * How long read-ahead stops after a failed fetch.
     */
    static final Duration PAUSE = Duration.ofSeconds(30);

    /**
     * Levels read ahead below a served packument.
     */
    static final int DEPTH = 2;

    /**
     * How long what read-ahead learnt and did is remembered.
     */
    private static final Duration MEMORY = Duration.ofHours(1);

    /**
     * Most packages remembered.
     */
    private static final int REMEMBERED = 50_000;

    /**
     * Most ranges remembered for one package.
     */
    private static final int RANGES = 16;

    /**
     * The {@code latest} dist-tag.
     */
    private static final String LATEST = "latest";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.npm.proxy";

    /**
     * Nanoseconds in a second.
     */
    private static final double SECOND = 1.0e9;

    /**
     * Settings.
     */
    private final Settings settings;

    /**
     * Fetch a packument unless it is stored.
     */
    private final Function<String, CompletableFuture<Outcome>> fetch;

    /**
     * Stored packument document of a package.
     */
    private final Function<String, CompletableFuture<Optional<Content>>> documents;

    /**
     * Executor fetches start on.
     */
    private final Executor executor;

    /**
     * Clock, nanoseconds.
     */
    private final LongSupplier nanos;

    /**
     * Runs a task later.
     */
    private final Delay delay;

    /**
     * Ranges parents asked for, by package.
     */
    private final Cache<String, Set<String>> ranges;

    /**
     * Ranges a served package was read ahead for, by package.
     */
    private final Cache<String, Set<String>> handled;

    /**
     * Read-ahead fetch of each package.
     */
    private final Cache<String, CompletableFuture<Outcome>> fetches;

    /**
     * Lowest depth each package version was read ahead at, by
     * {@code name@version}.
     */
    private final Cache<String, Integer> expanded;

    /**
     * Version a range installs, by {@code name} and range.
     */
    private final Cache<String, Optional<String>> selected;

    /**
     * Guards the fields below.
     */
    private final Object lock;

    /**
     * Fetches waiting.
     */
    private final Deque<Pending> queue;

    /**
     * Fetches running.
     */
    private int running;

    /**
     * Fetches allowed now.
     */
    private double tokens;

    /**
     * When {@link #tokens} was last refilled.
     */
    private long refilled;

    /**
     * Whether read-ahead is paused.
     */
    private boolean paused;

    /**
     * When a pause ends.
     */
    private long resume;

    /**
     * Whether a delayed drain is scheduled.
     */
    private boolean armed;

    /**
     * Ctor.
     *
     * @param settings Settings
     * @param fetch Fetch a packument unless it is stored
     * @param documents Stored packument document of a package
     */
    ReadAhead(
        final Settings settings,
        final Function<String, CompletableFuture<Outcome>> fetch,
        final Function<String, CompletableFuture<Optional<Content>>> documents
    ) {
        this(
            settings, fetch, documents,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool()), System::nanoTime,
            (nanos, task) -> CompletableFuture.delayedExecutor(
                nanos, TimeUnit.NANOSECONDS, ForkJoinPool.commonPool()
            ).execute(task)
        );
    }

    /**
     * Ctor.
     *
     * @param settings Settings
     * @param fetch Fetch a packument unless it is stored
     * @param documents Stored packument document of a package
     * @param executor Executor fetches start on
     * @param nanos Clock, nanoseconds
     * @param delay Runs a task later
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    ReadAhead(
        final Settings settings,
        final Function<String, CompletableFuture<Outcome>> fetch,
        final Function<String, CompletableFuture<Optional<Content>>> documents,
        final Executor executor,
        final LongSupplier nanos,
        final Delay delay
    ) {
        this.settings = settings;
        this.fetch = fetch;
        this.documents = documents;
        this.executor = executor;
        this.nanos = nanos;
        this.delay = delay;
        this.ranges = ReadAhead.memory();
        this.handled = ReadAhead.memory();
        this.fetches = ReadAhead.memory();
        this.expanded = ReadAhead.memory();
        this.selected = ReadAhead.memory();
        this.lock = new Object();
        this.queue = new ArrayDeque<>();
        this.tokens = settings.perSecond();
        this.refilled = nanos.getAsLong();
    }

    /**
     * A packument was served from a repository with cooldown: read ahead the
     * versions cooldown lets the client install.
     *
     * @param name Package name
     * @param decision Cooldown verdict the packument was served with
     */
    public void served(final String name, final PackumentDecision decision) {
        if (this.settings.enabled() && !this.pausedNow()) {
            final Map<String, String> wanted = new LinkedHashMap<>();
            final Set<String> known = this.ranges.getIfPresent(name);
            if (known == null || known.isEmpty()) {
                decision.resolve(ReadAhead.LATEST).ifPresent(
                    version -> wanted.put(ReadAhead.LATEST + '=' + version, ReadAhead.LATEST)
                );
            } else {
                known.forEach(range -> wanted.put(range, range));
            }
            final Set<String> fresh = this.fresh(name, wanted.keySet());
            if (!fresh.isEmpty()) {
                this.executor.execute(
                    () -> fresh.forEach(
                        key -> decision.select(wanted.get(key)).ifPresent(
                            version -> this.expand(name, version, 1)
                        )
                    )
                );
            }
        }
    }

    /**
     * A packument was served from a repository without cooldown: read ahead
     * the versions the client installs.
     *
     * @param name Package name
     */
    public void served(final String name) {
        if (this.settings.enabled() && !this.pausedNow()) {
            final Set<String> known = this.ranges.getIfPresent(name);
            final Set<String> wanted;
            if (known == null || known.isEmpty()) {
                wanted = Set.of(ReadAhead.LATEST);
            } else {
                wanted = Set.copyOf(known);
            }
            final Set<String> fresh = this.fresh(name, wanted);
            if (!fresh.isEmpty()) {
                this.executor.execute(
                    () -> fresh.forEach(range -> this.expandRange(name, range, 1))
                );
            }
        }
    }

    /**
     * Fetch packages unless stored, each once, reading nothing further.
     *
     * @param names Package names
     */
    void request(final Collection<String> names) {
        for (final String name : names) {
            this.request(name, "*", ReadAhead.DEPTH);
        }
    }

    /**
     * Keys a served package was not read ahead for yet; they are marked
     * read ahead.
     *
     * @param name Package name
     * @param keys Keys wanted
     * @return Keys not handled before
     */
    private Set<String> fresh(final String name, final Set<String> keys) {
        final Set<String> fresh = new HashSet<>();
        this.handled.asMap().compute(
            name,
            (key, done) -> {
                final Set<String> all;
                if (done == null) {
                    all = ConcurrentHashMap.newKeySet();
                } else {
                    all = done;
                }
                for (final String wanted : keys) {
                    if (all.add(wanted)) {
                        fresh.add(wanted);
                    }
                }
                return all;
            }
        );
        return fresh;
    }

    /**
     * Read ahead the version a range installs.
     *
     * @param name Package name
     * @param range Range
     * @param depth Depth of the package below the served one
     */
    private void expandRange(final String name, final String range, final int depth) {
        this.select(name, range).whenComplete(
            (version, error) -> {
                if (error == null) {
                    version.ifPresent(found -> this.expand(name, found, depth));
                } else {
                    this.unreadable(name, error);
                }
            }
        );
    }

    /**
     * Version a range installs, from the stored packument.
     *
     * @param name Package name
     * @param range Range
     * @return Version; empty when none satisfies it or nothing is stored
     */
    private CompletableFuture<Optional<String>> select(final String name, final String range) {
        final String key = name + ' ' + range;
        final Optional<String> known = this.selected.getIfPresent(key);
        final CompletableFuture<Optional<String>> result;
        if (known == null) {
            result = this.documents.apply(name).thenCompose(
                doc -> doc.map(
                    body -> new PackumentSkeleton(body).bytes().thenApply(
                        skeleton -> new PackumentDecision(skeleton).select(range)
                    )
                ).orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()))
            ).thenApply(
                version -> {
                    this.selected.put(key, version);
                    return version;
                }
            );
        } else {
            result = CompletableFuture.completedFuture(known);
        }
        return result;
    }

    /**
     * Request what one version of a stored package depends on.
     *
     * @param name Package name
     * @param version Version
     * @param depth Depth of the package below the served one
     */
    private void expand(final String name, final String version, final int depth) {
        final AtomicBoolean lower = new AtomicBoolean();
        this.expanded.asMap().compute(
            name + '@' + version,
            (key, done) -> {
                final Integer result;
                if (done == null || depth < done) {
                    lower.set(true);
                    result = depth;
                } else {
                    result = done;
                }
                return result;
            }
        );
        if (lower.get()) {
            this.documents.apply(name).thenCompose(
                doc -> doc.map(body -> new PackumentDependencies(body, version).ranges())
                    .orElseGet(() -> CompletableFuture.completedFuture(Map.of()))
            ).whenComplete(
                (deps, error) -> {
                    if (error == null) {
                        deps.forEach((dep, range) -> this.request(dep, range, depth));
                    } else {
                        this.unreadable(name, error);
                    }
                }
            );
        }
    }

    /**
     * Fetch a package unless stored, and below {@link #DEPTH} read ahead the
     * version the range installs.
     *
     * @param name Package name
     * @param range Range its parent asked for
     * @param depth Depth of the package below the served one
     */
    private void request(final String name, final String range, final int depth) {
        if (!this.settings.enabled()) {
            return;
        }
        this.ranges.asMap().compute(
            name,
            (key, known) -> {
                final Set<String> all;
                if (known == null) {
                    all = ConcurrentHashMap.newKeySet();
                } else {
                    all = known;
                }
                if (all.size() < ReadAhead.RANGES) {
                    all.add(range);
                }
                return all;
            }
        );
        final CompletableFuture<Outcome> fetched = this.fetch(name);
        if (depth < ReadAhead.DEPTH) {
            fetched.thenAccept(
                outcome -> {
                    if (outcome == Outcome.FETCHED || outcome == Outcome.STORED) {
                        this.executor.execute(() -> this.expandRange(name, range, depth + 1));
                    }
                }
            );
        }
    }

    /**
     * The read-ahead fetch of a package, started unless one is remembered.
     *
     * @param name Package name
     * @return What happens to it
     */
    private CompletableFuture<Outcome> fetch(final String name) {
        final CompletableFuture<Outcome> mine = new CompletableFuture<>();
        final CompletableFuture<Outcome> known = this.fetches.asMap().putIfAbsent(name, mine);
        final CompletableFuture<Outcome> result;
        if (known == null) {
            final boolean queued;
            synchronized (this.lock) {
                queued = !this.pausedNow() && this.queue.size() < ReadAhead.QUEUE
                    && this.queue.offer(new Pending(name, mine));
            }
            if (!queued) {
                this.skip(new Pending(name, mine));
            }
            this.drain();
            result = mine;
        } else {
            result = known;
        }
        return result;
    }

    /**
     * Give up a fetch: it may be asked for again.
     *
     * @param pending Fetch
     */
    private void skip(final Pending pending) {
        this.fetches.asMap().remove(pending.name(), pending.done());
        this.record(Outcome.SKIPPED);
        pending.done().complete(Outcome.SKIPPED);
    }

    /**
     * Log a stored packument that could not be read.
     *
     * @param name Package name
     * @param error Why
     */
    private void unreadable(final String name, final Throwable error) {
        EcsLogger.debug(ReadAhead.LOGGER)
            .message("npm read-ahead could not read a stored packument")
            .eventCategory("web")
            .eventAction("npm_read_ahead")
            .eventOutcome("failure")
            .field("repository.name", this.settings.repo())
            .field("package.name", name)
            .error(error)
            .log();
    }

    /**
     * Start what the caps allow.
     */
    private void drain() {
        final List<Pending> start = new ArrayList<>(0);
        final List<Pending> dropped = new ArrayList<>(0);
        long wait = 0L;
        synchronized (this.lock) {
            if (this.pausedNow()) {
                dropped.addAll(this.queue);
                this.queue.clear();
            }
            this.refill();
            while (this.running < this.settings.concurrency() && !this.queue.isEmpty()
                && this.tokens >= 1.0) {
                this.tokens -= 1.0;
                ++this.running;
                start.add(this.queue.poll());
            }
            if (!this.queue.isEmpty() && this.running < this.settings.concurrency()
                && !this.armed) {
                this.armed = true;
                wait = Math.max(
                    1L,
                    (long) Math.ceil((1.0 - this.tokens) * ReadAhead.SECOND / this.settings.perSecond())
                );
            }
        }
        dropped.forEach(this::skip);
        if (wait > 0L) {
            this.delay.after(wait, this::rearmed);
        }
        for (final Pending pending : start) {
            this.executor.execute(() -> this.launch(pending));
        }
    }

    /**
     * A delayed drain is due.
     */
    private void rearmed() {
        synchronized (this.lock) {
            this.armed = false;
        }
        this.drain();
    }

    /**
     * Fetch one package.
     *
     * @param pending Fetch
     */
    private void launch(final Pending pending) {
        CompletableFuture<Outcome> fetched;
        try {
            fetched = this.fetch.apply(pending.name());
        } catch (final RuntimeException ex) {
            fetched = CompletableFuture.failedFuture(ex);
        }
        fetched.handle(
            (outcome, error) -> {
                final Outcome result;
                if (error == null && outcome != null) {
                    result = outcome;
                } else {
                    result = Outcome.FAILED;
                    this.pause(pending.name(), error);
                }
                return result;
            }
        ).thenAccept(
            outcome -> {
                synchronized (this.lock) {
                    --this.running;
                }
                if (outcome == Outcome.FAILED) {
                    this.fetches.asMap().remove(pending.name(), pending.done());
                }
                this.record(outcome);
                pending.done().complete(outcome);
                this.drain();
            }
        );
    }

    /**
     * Stop read-ahead for {@link #PAUSE}.
     *
     * @param name Package whose fetch failed
     * @param error Failure
     */
    private void pause(final String name, final Throwable error) {
        final boolean started;
        synchronized (this.lock) {
            started = !this.pausedNow();
            this.paused = true;
            this.resume = this.nanos.getAsLong() + ReadAhead.PAUSE.toNanos();
        }
        if (started) {
            EcsLogger.info(ReadAhead.LOGGER)
                .message(
                    String.format(
                        Locale.ROOT, "npm read-ahead paused for %d s after a failed fetch",
                        ReadAhead.PAUSE.toSeconds()
                    )
                )
                .eventCategory("web")
                .eventAction("npm_read_ahead")
                .eventOutcome("failure")
                .field("repository.name", this.settings.repo())
                .field("package.name", name)
                .error(error)
                .log();
        }
    }

    /**
     * Whether read-ahead is paused now.
     *
     * @return True while paused
     */
    private boolean pausedNow() {
        synchronized (this.lock) {
            if (this.paused && this.nanos.getAsLong() - this.resume >= 0L) {
                this.paused = false;
            }
            return this.paused;
        }
    }

    /**
     * Add the tokens earned since the last refill, up to one second's worth.
     */
    private void refill() {
        final long now = this.nanos.getAsLong();
        this.tokens = Math.min(
            this.settings.perSecond(),
            this.tokens + (now - this.refilled) * this.settings.perSecond() / ReadAhead.SECOND
        );
        this.refilled = now;
    }

    /**
     * Record an outcome; a broken recorder is ignored.
     *
     * @param outcome Outcome
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private void record(final Outcome outcome) {
        try {
            this.settings.outcomes().accept(outcome.label());
        } catch (final RuntimeException ignored) {
            // metrics never break read-ahead
        }
    }

    /**
     * A bounded cache that forgets after {@link #MEMORY}.
     *
     * @param <V> Value type
     * @return Cache
     */
    private static <V> Cache<String, V> memory() {
        return Caffeine.newBuilder()
            .expireAfterWrite(ReadAhead.MEMORY)
            .maximumSize(ReadAhead.REMEMBERED)
            .build();
    }

    /**
     * A fetch waiting for its turn.
     *
     * @param name Package name
     * @param done Completed with what happened to it
     */
    private record Pending(String name, CompletableFuture<Outcome> done) {
    }

    /**
     * What happened to one package read ahead.
     *
     * @since 2.2.21
     */
    public enum Outcome {
        /**
         * Fetched from upstream and stored.
         */
        FETCHED("fetched"),
        /**
         * Already stored, or fetched by a request it joined.
         */
        STORED("stored"),
        /**
         * Upstream has no such package.
         */
        NOT_FOUND("not_found"),
        /**
         * The fetch failed; read-ahead pauses.
         */
        FAILED("failed"),
        /**
         * Not fetched: the queue was full or read-ahead was paused.
         */
        SKIPPED("skipped");

        /**
         * Metric label.
         */
        private final String label;

        /**
         * Ctor.
         *
         * @param label Metric label
         */
        Outcome(final String label) {
            this.label = label;
        }

        /**
         * Metric label.
         *
         * @return Label
         */
        public String label() {
            return this.label;
        }
    }

    /**
     * Read-ahead settings of one repository.
     *
     * @param enabled Whether read-ahead runs
     * @param concurrency Most fetches at once
     * @param perSecond Most fetches started per second
     * @param repo Repository name, for logs
     * @param outcomes Receives the label of each outcome
     * @since 2.2.21
     */
    public record Settings(
        boolean enabled, int concurrency, int perSecond, String repo, Consumer<String> outcomes
    ) {

        /**
         * Default for {@code PANTERA_NPM_READ_AHEAD_CONCURRENCY}.
         */
        public static final int CONCURRENCY = 16;

        /**
         * Default for {@code PANTERA_NPM_READ_AHEAD_RATE}.
         */
        public static final int RATE = 100;

        /**
         * Read-ahead switched off.
         */
        public static final Settings OFF = new Settings(
            false, Settings.CONCURRENCY, Settings.RATE, "", outcome -> { }
        );

        /**
         * Settings from {@code PANTERA_NPM_READ_AHEAD} (on unless
         * {@code false}), {@code PANTERA_NPM_READ_AHEAD_CONCURRENCY} and
         * {@code PANTERA_NPM_READ_AHEAD_RATE} (per second, per repository);
         * a limit below 1 keeps its default.
         *
         * @param repo Repository name
         * @param outcomes Receives the label of each outcome
         * @return Settings
         */
        public static Settings fromEnv(final String repo, final Consumer<String> outcomes) {
            return new Settings(
                ConfigDefaults.getBoolean("PANTERA_NPM_READ_AHEAD", true),
                Settings.positive(
                    ConfigDefaults.getInt("PANTERA_NPM_READ_AHEAD_CONCURRENCY", Settings.CONCURRENCY),
                    Settings.CONCURRENCY
                ),
                Settings.positive(
                    ConfigDefaults.getInt("PANTERA_NPM_READ_AHEAD_RATE", Settings.RATE),
                    Settings.RATE
                ),
                repo, outcomes
            );
        }

        /**
         * A limit, or its default when below 1.
         *
         * @param value Configured value
         * @param fallback Default
         * @return Limit
         */
        private static int positive(final int value, final int fallback) {
            final int result;
            if (value < 1) {
                result = fallback;
            } else {
                result = value;
            }
            return result;
        }
    }

    /**
     * Runs a task later.
     *
     * @since 2.2.21
     */
    @FunctionalInterface
    interface Delay {

        /**
         * Run a task later.
         *
         * @param nanos Delay, nanoseconds
         * @param task Task
         */
        void after(long nanos, Runnable task);
    }
}
