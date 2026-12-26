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
package com.auto1.pantera.settings;

import com.auto1.pantera.db.dao.AuthSettingsDao;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.log.EcsLogger;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Loads the global file-proxy metadata settings: the globs of the paths that
 * are refreshed in the background ({@value #KEY_PATHS}, a JSON array of
 * strings) and the age of a stored copy that starts a refresh
 * ({@value #KEY_MAX_AGE}, ISO-8601). A repository overrides them with its own
 * {@code metadata_paths} / {@code metadata_max_age}.
 *
 * <p>Each field resolves on its own: DB row in {@code auth_settings} → env var
 * ({@code PANTERA_FILE_PROXY_METADATA_PATHS}, a JSON array;
 * {@code PANTERA_FILE_PROXY_METADATA_MAX_AGE}) → default ({@code **}{@code /index.json},
 * {@code PT2H}). A tier whose value is not valid is skipped. {@code []} is a
 * valid list: no path is refreshed.</p>
 *
 * <p>{@code VertxMain} calls {@link #install(AuthSettingsDao)} at boot
 * unconditionally ({@code null} DAO without a database), which also installs
 * the loader into {@link FileProxyMetadataSettingsRegistry} for
 * {@code files-adapter}. A write through the admin API reloads this node with
 * {@link #invalidate()}; every node re-reads the rows now and then with
 * {@link #refresh()}.</p>
 *
 * @since 2.2.21
 */
public final class FileProxyMetadataSettingsLoader implements Supplier<MetadataFreshness> {

    /**
     * Key of the globs in {@code auth_settings}.
     */
    public static final String KEY_PATHS = "file_proxy_metadata_paths";

    /**
     * Key of the period in {@code auth_settings}.
     */
    public static final String KEY_MAX_AGE = "file_proxy_metadata_max_age";

    /**
     * Env var of the globs.
     */
    static final String ENV_PATHS = "PANTERA_FILE_PROXY_METADATA_PATHS";

    /**
     * Env var of the period.
     */
    static final String ENV_MAX_AGE = "PANTERA_FILE_PROXY_METADATA_MAX_AGE";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.settings";

    /**
     * Process-wide loader installed by {@code VertxMain}.
     */
    private static volatile FileProxyMetadataSettingsLoader installed;

    /**
     * Settings table, or {@code null} without a database.
     */
    private final AuthSettingsDao dao;

    /**
     * Env-var lookup, keyed by the full variable name.
     */
    private final Function<String, String> envLookup;

    /**
     * Loaded settings.
     */
    private final AtomicReference<MetadataFreshness> cached = new AtomicReference<>();

    /**
     * Public ctor: real env lookup.
     * @param dao Auth settings DAO, or {@code null} for a DB-less boot
     */
    public FileProxyMetadataSettingsLoader(final AuthSettingsDao dao) {
        this(dao, System::getenv);
    }

    /**
     * Ctor with an env lookup seam for tests.
     * @param dao Auth settings DAO, or {@code null} for a DB-less boot
     * @param envLookup Env-var lookup, keyed by the full variable name
     */
    FileProxyMetadataSettingsLoader(
        final AuthSettingsDao dao, final Function<String, String> envLookup
    ) {
        this.dao = dao;
        this.envLookup = envLookup;
    }

    /**
     * Install the process-wide loader, read the values at once and hand the
     * loader to {@link FileProxyMetadataSettingsRegistry}.
     * @param dao Auth settings DAO, or {@code null} without a database
     */
    public static synchronized void install(final AuthSettingsDao dao) {
        FileProxyMetadataSettingsLoader.install(dao, System::getenv);
    }

    /**
     * Test seam: install with an injectable env-var lookup.
     * @param dao Auth settings DAO, or {@code null}
     * @param envLookup Env-var lookup, keyed by the full variable name
     */
    static synchronized void install(
        final AuthSettingsDao dao, final Function<String, String> envLookup
    ) {
        final FileProxyMetadataSettingsLoader loader =
            new FileProxyMetadataSettingsLoader(dao, envLookup);
        loader.get();
        FileProxyMetadataSettingsLoader.installed = loader;
        FileProxyMetadataSettingsRegistry.install(loader);
    }

    /**
     * Clear the installed loader and the registry it fed (tests, shutdown).
     */
    public static synchronized void uninstall() {
        FileProxyMetadataSettingsLoader.installed = null;
        FileProxyMetadataSettingsRegistry.uninstall();
    }

    /**
     * The installed loader.
     * @return Loader, or {@code null} if none is installed
     */
    public static FileProxyMetadataSettingsLoader installed() {
        return FileProxyMetadataSettingsLoader.installed;
    }

    /**
     * Supplier of the settings in force: the installed loader's, or the
     * defaults when none is installed.
     * @return Supplier to read on every decision
     */
    public static Supplier<MetadataFreshness> activeSupplier() {
        return () -> {
            final FileProxyMetadataSettingsLoader current =
                FileProxyMetadataSettingsLoader.installed;
            return current == null ? MetadataFreshness.defaults() : current.get();
        };
    }

    @Override
    public MetadataFreshness get() {
        final MetadataFreshness current = this.cached.get();
        if (current != null) {
            return current;
        }
        this.cached.compareAndSet(null, this.load());
        return this.cached.get();
    }

    /**
     * Read the rows again and replace the cached value; called after a write.
     */
    public void invalidate() {
        this.cached.set(this.load());
    }

    /**
     * Read the rows again for a change made through another node
     * ({@code auth_settings} sends no notification). A read that fails keeps
     * the value in use, so a short outage does not switch it to the env var
     * or the default.
     */
    public void refresh() {
        if (this.dao == null) {
            return;
        }
        final MetadataFreshness next;
        try {
            next = this.resolve(true);
        } catch (final IllegalStateException ex) {
            EcsLogger.debug(LOGGER)
                .message("Could not re-read the file-proxy metadata settings; keeping them")
                .eventCategory("database")
                .eventAction("file_proxy_metadata_settings_load")
                .eventOutcome("failure")
                .field("log.source", "application")
                .error(ex)
                .log();
            return;
        }
        final MetadataFreshness before = this.cached.getAndSet(next);
        if (before != null && !before.equals(next)) {
            EcsLogger.info(LOGGER)
                .message("File-proxy metadata settings changed in the database: "
                    + before.globs() + " " + before.maxAge() + " -> "
                    + next.globs() + " " + next.maxAge())
                .eventCategory("configuration")
                .eventAction("file_proxy_metadata_settings_load")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Resolve every field: DB row, env var, default.
     * @return Settings
     */
    private MetadataFreshness load() {
        MetadataFreshness res;
        try {
            res = this.resolve(false);
        } catch (final IllegalStateException ex) {
            res = MetadataFreshness.defaults();
        }
        return res;
    }

    /**
     * Resolve every field.
     * @param strict Whether a database that cannot be read is an error
     *  instead of an absent row
     * @return Settings
     */
    private MetadataFreshness resolve(final boolean strict) {
        final MetadataFreshness defaults = MetadataFreshness.defaults();
        final Optional<List<String>> paths = this.globs(strict);
        final Optional<Duration> age = this.age(strict);
        return new MetadataFreshness(
            paths.orElse(defaults.globs()), age.orElse(defaults.maxAge())
        );
    }

    private Optional<List<String>> globs(final boolean strict) {
        Optional<List<String>> res = FileProxyMetadataSettingsLoader.parseGlobs(
            this.row(KEY_PATHS, strict)
        );
        if (res.isEmpty()) {
            res = FileProxyMetadataSettingsLoader.parseGlobs(
                Optional.ofNullable(this.envLookup.apply(ENV_PATHS))
            );
        }
        return res;
    }

    private Optional<Duration> age(final boolean strict) {
        Optional<Duration> res = FileProxyMetadataSettingsLoader.parseAge(
            this.row(KEY_MAX_AGE, strict)
        );
        if (res.isEmpty()) {
            res = FileProxyMetadataSettingsLoader.parseAge(
                Optional.ofNullable(this.envLookup.apply(ENV_MAX_AGE))
            );
        }
        return res;
    }

    /**
     * A row of the settings table. A database that cannot be read is an
     * absent row, unless {@code strict}.
     * @param key Key
     * @param strict Whether to fail on an unreadable database
     * @return Value
     */
    private Optional<String> row(final String key, final boolean strict) {
        Optional<String> res = Optional.empty();
        if (this.dao != null) {
            try {
                res = this.dao.get(key);
            } catch (final IllegalStateException ex) {
                if (strict) {
                    throw ex;
                }
                EcsLogger.warn(LOGGER)
                    .message("Could not read " + key + " from the database; using the env var "
                        + "or the default")
                    .eventCategory("database")
                    .eventAction("file_proxy_metadata_settings_load")
                    .eventOutcome("failure")
                    .field("log.source", "application")
                    .error(ex)
                    .log();
            }
        }
        return res;
    }

    /**
     * Parse a JSON array of valid globs.
     * @param raw Value, if any
     * @return Globs, empty when the value is absent or not valid
     */
    static Optional<List<String>> parseGlobs(final Optional<String> raw) {
        Optional<List<String>> res = Optional.empty();
        if (raw.isPresent()) {
            try {
                final JsonArray array = new JsonArray(raw.get().trim());
                final List<String> globs = new ArrayList<>(array.size());
                for (final Object item : array) {
                    if (!(item instanceof String)) {
                        return Optional.empty();
                    }
                    globs.add((String) item);
                }
                res = Optional.of(new MetadataFreshness(globs, Duration.ofSeconds(1)).globs());
            } catch (final DecodeException | ClassCastException | IllegalArgumentException ex) {
                res = Optional.empty();
            }
        }
        return res;
    }

    /**
     * Parse a positive ISO-8601 duration.
     * @param raw Value, if any
     * @return Duration, empty when the value is absent or not valid
     */
    static Optional<Duration> parseAge(final Optional<String> raw) {
        Optional<Duration> res = Optional.empty();
        if (raw.isPresent()) {
            try {
                final Duration age = MetadataFreshness.parsePeriod(raw.get());
                res = Optional.of(new MetadataFreshness(List.of(), age).maxAge());
            } catch (final IllegalArgumentException ex) {
                res = Optional.empty();
            }
        }
        return res;
    }
}
