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
package com.auto1.pantera.settings.repo;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.blob.DownloadMode;
import com.auto1.pantera.asto.blob.DownloadPolicy;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.client.RemoteConfig;
import com.auto1.pantera.misc.Json2Yaml;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.test.TestStoragesCache;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Test for {@link RepoConfig}.
 */
public final class RepoConfigTest {

    private StoragesCache cache;

    @BeforeEach
    public void setUp() {
        this.cache = new TestStoragesCache();
    }

    @Test
    public void readsCustom() throws Exception {
        final YamlMapping yaml = readFull().settings().orElseThrow();
        Assertions.assertEquals("custom-value", yaml.string("custom-property"));
    }

    @Test
    public void failsToReadCustom() throws Exception {
        Assertions.assertTrue(readMin().settings().isEmpty());
    }

    @Test
    public void readContentLengthMax() throws Exception {
        Assertions.assertEquals(Optional.of(123L), readFull().contentLengthMax());
    }

    @Test
    void remotesPriority() throws Exception {
        List<RemoteConfig> remotes = readFull().remotes();
        Assertions.assertEquals(4, remotes.size());
        Assertions.assertEquals(new RemoteConfig(URI.create("host4.com"), 200, null, null), remotes.getFirst());
        Assertions.assertEquals(new RemoteConfig(URI.create("host1.com"), 100, null, null), remotes.get(1));
        Assertions.assertEquals(new RemoteConfig(URI.create("host2.com"), 0, "test_user", "12345"), remotes.get(2));
        Assertions.assertEquals(new RemoteConfig(URI.create("host3.com"), -10, null, null), remotes.get(3));
    }

    @Test
    public void readEmptyContentLengthMax() throws Exception {
        Assertions.assertTrue(readMin().contentLengthMax().isEmpty());
    }

    @Test
    public void readsPortWhenSpecified() throws Exception {
        Assertions.assertEquals(OptionalInt.of(1234), readFull().port());
    }

    @Test
    public void readsEmptyPortWhenNotSpecified() throws Exception {
        Assertions.assertEquals(OptionalInt.empty(), readMin().port());
    }

    @Test
    public void readsRepositoryTypeRepoPart() throws Exception {
        Assertions.assertEquals("maven", readMin().type());
    }

    @Test
    public void throwExceptionWhenPathNotSpecified() {
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> repoCustom().path()
        );
    }

    @Test
    public void getPathPart() throws Exception {
        Assertions.assertEquals("mvn", readFull().path());
    }

    @Test
    public void getUrlWhenUrlIsCorrect() {
        final String target = "http://host:8080/correct";
        Assertions.assertEquals(target, repoCustom(target).url().toString());
    }

    @Test
    public void throwExceptionWhenUrlIsMalformed() {
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> repoCustom("host:8080/without/scheme").url()
        );
    }

    /**
     * Local {@code npm} repositories still hard-require {@code url:} --
     * unlike {@code npm-proxy}, {@code NpmrcAuthSlice} and the local {@code
     * DownloadPackageSlice}'s {@code Tarballs} rewriter have no
     * client-facing-base fallback and read {@code cfg.url()} directly (see
     * {@code RepositorySlices}'s {@code "npm"} case). This is the exact
     * failure surface a stack with a local {@code npm.yaml} missing {@code
     * url:} hits on first request -- guarding it here at the accessor level
     * covers the whole call site without needing to construct the full
     * {@code NpmSlice} dependency graph.
     */
    @Test
    public void throwsExceptionWhenUrlNotSpecifiedForLocalNpm() {
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> RepoConfig.from(
                Yaml.createYamlMappingBuilder().add(
                    "repo", Yaml.createYamlMappingBuilder()
                        .add("type", "npm")
                        .add(
                            "storage",
                            Yaml.createYamlMappingBuilder()
                                .add("type", "fs")
                                .add("path", "/var/pantera/data")
                                .build()
                        )
                        .build()
                ).build(),
                new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
                new Key.From("repo-npm-no-url.yml"), cache, false
            ).url()
        );
    }

    @Test
    public void throwsExceptionWhenStorageWithDefaultAliasesNotConfigured() {
        Assertions.assertEquals("Storage is not configured",
            Assertions.assertThrows(
                IllegalStateException.class,
                () -> repoCustom().storage()
            ).getMessage());
    }

    @Test
    public void throwsExceptionForInvalidStorageConfig() {
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> RepoConfig.from(
                Yaml.createYamlMappingBuilder().add(
                    "repo", Yaml.createYamlMappingBuilder()
                        .add(
                            "storage", Yaml.createYamlSequenceBuilder()
                                .add("wrong because sequence").build()
                        ).build()
                ).build(),
                new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
                new Key.From("key"), cache, false
            ).storage()
        );
    }

    @Test
    public void readsCooldownDuration() throws Exception {
        Assertions.assertEquals(
            Optional.of(Duration.ofDays(30)),
            readFromResource("repo-cooldown-config.yml").cooldownDuration()
        );
    }

    @Test
    public void cooldownDurationEmptyWhenNotConfigured() throws Exception {
        Assertions.assertEquals(Optional.empty(), readMin().cooldownDuration());
    }

    @Test
    public void cooldownDurationEmptyWhenFullConfigHasNoCooldown() throws Exception {
        Assertions.assertEquals(Optional.empty(), readFull().cooldownDuration());
    }

    @Test
    public void downloadModeDefaultsToStreamWhenNotConfigured() throws Exception {
        Assertions.assertEquals(DownloadMode.STREAM, readMin().downloadMode());
    }

    @Test
    public void downloadModeParsesRedirect() {
        Assertions.assertEquals(DownloadMode.REDIRECT, repoWithDownloadMode("redirect").downloadMode());
    }

    @Test
    public void downloadModeParsesAuto() {
        Assertions.assertEquals(DownloadMode.AUTO, repoWithDownloadMode("auto").downloadMode());
    }

    @Test
    public void downloadModeIsCaseInsensitive() {
        Assertions.assertEquals(DownloadMode.REDIRECT, repoWithDownloadMode("REDIRECT").downloadMode());
    }

    @Test
    public void downloadModeDefaultsToStreamForUnrecognizedValue() {
        Assertions.assertEquals(DownloadMode.STREAM, repoWithDownloadMode("bogus").downloadMode());
    }

    @Test
    public void presignTtlSecondsDefaultsWhenNotConfigured() throws Exception {
        Assertions.assertEquals(DownloadPolicy.DEFAULT_PRESIGN_TTL_SECONDS, readMin().presignTtlSeconds());
    }

    @Test
    public void presignTtlSecondsReadsConfiguredValue() {
        Assertions.assertEquals(120L, repoCustomWithSettings(builder -> builder.add("presign-ttl-seconds", "120")).presignTtlSeconds());
    }

    @Test
    public void presignTtlSecondsFallsBackWhenNonPositive() {
        Assertions.assertEquals(
            DownloadPolicy.DEFAULT_PRESIGN_TTL_SECONDS,
            repoCustomWithSettings(builder -> builder.add("presign-ttl-seconds", "0")).presignTtlSeconds()
        );
    }

    @Test
    void immutableByDefault() throws Exception {
        Assertions.assertTrue(readMin().immutable());
    }

    @Test
    void immutableFalseOnlyWhenExplicitlyFalse() {
        Assertions.assertAll(
            () -> Assertions.assertFalse(
                withImmutable("false").immutable(), "explicit false is mutable"
            ),
            () -> Assertions.assertFalse(
                withImmutable("FALSE").immutable(), "false is case-insensitive"
            ),
            () -> Assertions.assertTrue(
                withImmutable("true").immutable(), "explicit true is immutable"
            ),
            () -> Assertions.assertTrue(
                withImmutable("no").immutable(), "anything but false is immutable"
            )
        );
    }

    @Test
    public void downloadPolicyBundlesModeAndTtl() {
        final RepoConfig cfg = repoCustomWithSettings(
            builder -> builder.add("download-mode", "redirect").add("presign-ttl-seconds", "300")
        );
        Assertions.assertEquals(new DownloadPolicy(DownloadMode.REDIRECT, 300L), cfg.downloadPolicy());
    }

    private RepoConfig repoWithDownloadMode(final String mode) {
        return repoCustomWithSettings(builder -> builder.add("download-mode", mode));
    }

    private RepoConfig repoCustomWithSettings(
        final java.util.function.UnaryOperator<com.amihaiemil.eoyaml.YamlMappingBuilder> extra
    ) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo", extra.apply(
                    Yaml.createYamlMappingBuilder()
                        .add("type", "maven")
                        .add("url", "http://host:8080/correct")
                )
                    .build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo-download-mode.yml"), cache, false
        );
    }

    @Test
    void immutableReadsDatabaseJsonBooleans() {
        Assertions.assertAll(
            () -> Assertions.assertFalse(
                fromJson("{\"repo\":{\"type\":\"file\",\"immutable\":false}}").immutable(),
                "JSON false is mutable"
            ),
            () -> Assertions.assertTrue(
                fromJson("{\"repo\":{\"type\":\"file\",\"immutable\":true}}").immutable(),
                "JSON true is immutable"
            ),
            () -> Assertions.assertTrue(
                fromJson("{\"repo\":{\"type\":\"file\"}}").immutable(),
                "missing key is immutable"
            )
        );
    }

    @Test
    void releaseImmutableIsADeprecatedAliasWhenImmutableIsAbsent() {
        Assertions.assertAll(
            () -> Assertions.assertFalse(
                fromJson("{\"repo\":{\"type\":\"maven\",\"releaseImmutable\":false}}")
                    .immutable(),
                "releaseImmutable: false alone makes the repository mutable"
            ),
            () -> Assertions.assertTrue(
                fromJson("{\"repo\":{\"type\":\"maven\",\"releaseImmutable\":true}}")
                    .immutable(),
                "releaseImmutable: true alone keeps it immutable"
            )
        );
    }

    @Test
    void immutableTakesPrecedenceOverReleaseImmutable() {
        Assertions.assertAll(
            () -> Assertions.assertTrue(
                fromJson(
                    "{\"repo\":{\"type\":\"maven\",\"immutable\":true,\"releaseImmutable\":false}}"
                ).immutable(),
                "immutable: true wins over releaseImmutable: false"
            ),
            () -> Assertions.assertFalse(
                fromJson(
                    "{\"repo\":{\"type\":\"maven\",\"immutable\":false,\"releaseImmutable\":true}}"
                ).immutable(),
                "immutable: false wins over releaseImmutable: true"
            )
        );
    }

    private RepoConfig withImmutable(final String value) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo", Yaml.createYamlMappingBuilder()
                    .add("type", "file")
                    .add("immutable", value)
                    .build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo-immutable"), cache, false
        );
    }

    private RepoConfig fromJson(final String json) {
        return RepoConfig.from(
            new Json2Yaml().apply(json),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo-json"), cache, false
        );
    }

    private RepoConfig readFull() throws Exception {
        return readFromResource("repo-full-config.yml");
    }

    private RepoConfig readMin() throws Exception {
        return readFromResource("repo-min-config.yml");
    }

    private RepoConfig repoCustom() {
        return repoCustom("http://host:8080/correct");
    }

    private RepoConfig repoCustom(final String value) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo", Yaml.createYamlMappingBuilder()
                    .add("type", "maven")
                    .add("url", value)
                    .build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo-custom.yml"), cache, false
        );
    }

    private RepoConfig readFromResource(final String name) throws IOException {
        return RepoConfig.from(
            Yaml.createYamlInput(
                new TestResource(name).asInputStream()
            ).readYamlMapping(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name), cache, false
        );
    }

    @Test
    void tagRefreshIsEmptyWithoutTheKey() {
        Assertions.assertEquals(
            Optional.empty(),
            fromJson("{\"repo\":{\"type\":\"docker-proxy\"}}").tagRefresh()
        );
    }

    @Test
    void tagRefreshReadsItsSeconds() {
        Assertions.assertAll(
            () -> Assertions.assertEquals(
                Optional.of(Duration.ofSeconds(600)),
                fromJson("{\"repo\":{\"type\":\"docker-proxy\",\"tag_refresh_seconds\":600}}")
                    .tagRefresh(),
                "a JSON number of a database config"
            ),
            () -> Assertions.assertEquals(
                Optional.of(Duration.ZERO),
                fromJson("{\"repo\":{\"type\":\"docker-proxy\",\"tag_refresh_seconds\":0}}")
                    .tagRefresh(),
                "0 re-checks on every request"
            ),
            () -> Assertions.assertEquals(
                Optional.of(Duration.ofDays(365)),
                withTagRefresh("31536000").tagRefresh(),
                "the largest age, from a YAML file"
            )
        );
    }

    @Test
    void tagRefreshIgnoresAnInvalidValue() {
        Assertions.assertAll(
            () -> Assertions.assertEquals(
                Optional.empty(), withTagRefresh("-1").tagRefresh(), "negative"
            ),
            () -> Assertions.assertEquals(
                Optional.empty(), withTagRefresh("31536001").tagRefresh(), "above a year"
            ),
            () -> Assertions.assertEquals(
                Optional.empty(), withTagRefresh("1h").tagRefresh(), "not a number"
            ),
            () -> Assertions.assertEquals(
                Optional.empty(),
                fromJson("{\"repo\":{\"type\":\"docker-proxy\",\"tag_refresh_seconds\":2.5}}")
                    .tagRefresh(),
                "a fraction"
            ),
            () -> Assertions.assertEquals(
                Optional.empty(),
                fromJson("{\"repo\":{\"type\":\"docker-proxy\",\"tag_refresh_seconds\":[60]}}")
                    .tagRefresh(),
                "not a scalar"
            )
        );
    }

    @Test
    void anonymousWriteOnlyOnHosted() {
        Assertions.assertAll(
            () -> Assertions.assertTrue(
                fromJson("{\"repo\":{\"type\":\"maven\",\"anonymous_write\":true}}")
                    .anonymousWrite(),
                "hosted keeps it"
            ),
            () -> Assertions.assertFalse(
                fromJson("{\"repo\":{\"type\":\"maven-group\",\"anonymous_write\":true}}")
                    .anonymousWrite(),
                "group ignores it"
            ),
            () -> Assertions.assertFalse(
                fromJson("{\"repo\":{\"type\":\"maven-proxy\",\"anonymous_write\":true}}")
                    .anonymousWrite(),
                "proxy ignores it"
            ),
            () -> Assertions.assertFalse(
                fromJson("{\"repo\":{\"type\":\"maven\"}}").anonymousWrite(),
                "unset is off"
            )
        );
    }

    @Test
    void tagRefreshKeepsItsAnswer() {
        final RepoConfig cfg = withTagRefresh("soon");
        Assertions.assertAll(
            () -> Assertions.assertEquals(Optional.empty(), cfg.tagRefresh(), "first read"),
            () -> Assertions.assertEquals(Optional.empty(), cfg.tagRefresh(), "second read")
        );
    }

    private RepoConfig withTagRefresh(final String value) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo", Yaml.createYamlMappingBuilder()
                    .add("type", "docker-proxy")
                    .add("tag_refresh_seconds", value)
                    .build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("repo-tag-refresh"), cache, false
        );
    }
}
