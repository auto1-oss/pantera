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
import com.auto1.pantera.test.InMemoryAuthSettings;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link FileProxyMetadataSettingsLoader}: DB row, env var and
 * default tiers per field, invalid values, and reloads.
 *
 * @since 2.2.21
 */
final class FileProxyMetadataSettingsLoaderTest {

    /**
     * Env var of the paths.
     */
    private static final String ENV_PATHS = "PANTERA_FILE_PROXY_METADATA_PATHS";

    /**
     * Env var of the period.
     */
    private static final String ENV_AGE = "PANTERA_FILE_PROXY_METADATA_MAX_AGE";

    @AfterEach
    void tearDown() {
        FileProxyMetadataSettingsLoader.uninstall();
    }

    @Test
    void defaultsAreIndexJsonAndTwoHours() {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new InMemoryAuthSettings().dao(), Map.<String, String>of()::get
        ).get();
        MatcherAssert.assertThat(
            "paths", got.globs(), new IsEqual<>(List.of("**/index.json"))
        );
        MatcherAssert.assertThat("period", got.maxAge(), new IsEqual<>(Duration.ofHours(2)));
    }

    @Test
    void databaseRowWinsOverEnv() {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new InMemoryAuthSettings(
                Map.of(
                    FileProxyMetadataSettingsLoader.KEY_PATHS, "[\"**/versions.json\",\"*.xml\"]",
                    FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT30M"
                )
            ).dao(),
            Map.of(ENV_PATHS, "[\"env.json\"]", ENV_AGE, "PT5H")::get
        ).get();
        MatcherAssert.assertThat(
            "paths", got.globs(), new IsEqual<>(List.of("**/versions.json", "*.xml"))
        );
        MatcherAssert.assertThat("period", got.maxAge(), new IsEqual<>(Duration.ofMinutes(30)));
    }

    @Test
    void envAppliesWithoutARowAndWithoutADatabase() {
        FileProxyMetadataSettingsLoader.install(
            null, Map.of(ENV_PATHS, "[\"env.json\"]", ENV_AGE, "PT5H")::get
        );
        final MetadataFreshness got = FileProxyMetadataSettingsLoader.activeSupplier().get();
        MatcherAssert.assertThat("paths", got.globs(), new IsEqual<>(List.of("env.json")));
        MatcherAssert.assertThat("period", got.maxAge(), new IsEqual<>(Duration.ofHours(5)));
    }

    @Test
    void fieldsResolveIndependently() {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new InMemoryAuthSettings(
                Map.of(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT1H")
            ).dao(),
            Map.of(ENV_PATHS, "[\"env.json\"]")::get
        ).get();
        MatcherAssert.assertThat(
            "paths come from the env", got.globs(), new IsEqual<>(List.of("env.json"))
        );
        MatcherAssert.assertThat(
            "the period comes from the row", got.maxAge(), new IsEqual<>(Duration.ofHours(1))
        );
    }

    @Test
    void emptyListMeansNoMetadataPaths() {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new InMemoryAuthSettings(
                Map.of(FileProxyMetadataSettingsLoader.KEY_PATHS, "[]")
            ).dao(),
            Map.<String, String>of()::get
        ).get();
        MatcherAssert.assertThat(got.globs(), new IsEqual<>(List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{}", "[1]", "[\"a/[b\"]", "[\" \"]", "", "[null]"})
    void invalidPathsRowFallsBackToEnv(final String value) {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new InMemoryAuthSettings(
                Map.of(FileProxyMetadataSettingsLoader.KEY_PATHS, value)
            ).dao(),
            Map.of(ENV_PATHS, "[\"env.json\"]")::get
        ).get();
        MatcherAssert.assertThat(got.globs(), new IsEqual<>(List.of("env.json")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2 hours", "PT0S", "-PT1H", "", "7200"})
    void invalidPeriodRowFallsBackToEnvThenDefault(final String value) {
        final InMemoryAuthSettings table = new InMemoryAuthSettings(
            Map.of(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, value)
        );
        MatcherAssert.assertThat(
            "env tier",
            new FileProxyMetadataSettingsLoader(
                table.dao(), Map.of(ENV_AGE, "PT5H")::get
            ).get().maxAge(),
            new IsEqual<>(Duration.ofHours(5))
        );
        MatcherAssert.assertThat(
            "default tier",
            new FileProxyMetadataSettingsLoader(
                table.dao(), Map.of(ENV_AGE, "soon")::get
            ).get().maxAge(),
            new IsEqual<>(Duration.ofHours(2))
        );
    }

    @Test
    void unreadableDatabaseFallsBackToEnv() {
        final MetadataFreshness got = new FileProxyMetadataSettingsLoader(
            new AuthSettingsDao(
                (DataSource) java.lang.reflect.Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                    (target, method, args) -> {
                        throw new java.sql.SQLException("database down");
                    }
                )
            ),
            Map.of(ENV_AGE, "PT5H")::get
        ).get();
        MatcherAssert.assertThat(got.maxAge(), new IsEqual<>(Duration.ofHours(5)));
    }

    @Test
    void invalidateReadsTheNewRow() {
        final InMemoryAuthSettings table = new InMemoryAuthSettings(
            Map.of(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT1H")
        );
        FileProxyMetadataSettingsLoader.install(table.dao(), Map.<String, String>of()::get);
        table.rows().put(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT10M");
        MatcherAssert.assertThat(
            "kept until a reload",
            FileProxyMetadataSettingsLoader.activeSupplier().get().maxAge(),
            new IsEqual<>(Duration.ofHours(1))
        );
        FileProxyMetadataSettingsLoader.installed().invalidate();
        MatcherAssert.assertThat(
            "a reload reads the new row",
            FileProxyMetadataSettingsLoader.activeSupplier().get().maxAge(),
            new IsEqual<>(Duration.ofMinutes(10))
        );
    }

    @Test
    void refreshReadsARowAnotherNodeChanged() {
        final InMemoryAuthSettings table = new InMemoryAuthSettings(
            Map.of(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT1H")
        );
        final FileProxyMetadataSettingsLoader loader = new FileProxyMetadataSettingsLoader(
            table.dao(), Map.<String, String>of()::get
        );
        loader.get();
        table.rows().put(FileProxyMetadataSettingsLoader.KEY_MAX_AGE, "PT10M");
        table.down(true);
        loader.refresh();
        MatcherAssert.assertThat(
            "a failed re-read keeps the value in use",
            loader.get().maxAge(), new IsEqual<>(Duration.ofHours(1))
        );
        table.down(false);
        loader.refresh();
        MatcherAssert.assertThat(
            "a re-read takes the new row", loader.get().maxAge(), new IsEqual<>(Duration.ofMinutes(10))
        );
    }

    @Test
    void installFeedsTheRegistryAndUninstallClearsIt() {
        FileProxyMetadataSettingsLoader.install(
            null, Map.of(ENV_PATHS, "[\"env.json\"]")::get
        );
        MatcherAssert.assertThat(
            "files-adapter reads the loader's value",
            FileProxyMetadataSettingsRegistry.active().globs(),
            new IsEqual<>(List.of("env.json"))
        );
        FileProxyMetadataSettingsLoader.uninstall();
        MatcherAssert.assertThat(
            "defaults again",
            FileProxyMetadataSettingsRegistry.active(), new IsEqual<>(MetadataFreshness.defaults())
        );
    }
}
