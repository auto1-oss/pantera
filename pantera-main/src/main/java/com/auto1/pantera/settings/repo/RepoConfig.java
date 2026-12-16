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

import com.amihaiemil.eoyaml.Scalar;
import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlNode;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader;
import com.auto1.pantera.api.v1.RepoKind;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.SubStorage;
import com.auto1.pantera.asto.blob.DownloadMode;
import com.auto1.pantera.asto.blob.DownloadPolicy;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.http.client.RemoteConfig;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.settings.StorageByAlias;
import com.google.common.base.Strings;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Repository configuration.
 */
public final class RepoConfig {

    /**
     * Flat key of a docker-proxy repository's own tag refresh age.
     */
    private static final String TAG_REFRESH = "tag_refresh_seconds";

    /**
     * Largest tag refresh age a repository may set, in seconds.
     */
    private static final long TAG_REFRESH_MAX = DockerTagRefreshSettingsLoader.MAX_SECONDS;

    public static RepoConfig from(
        YamlMapping yaml,
        StorageByAlias aliases,
        Key prefix,
        StoragesCache cache,
        boolean metrics
    ) {
        return RepoConfig.from(yaml, aliases, prefix.string(), prefix, cache, metrics);
    }

    /**
     * Repository config whose data directory is not its name: a repository
     * keeps the key it was created with, so a rename moves no data.
     *
     * @param yaml Repository settings
     * @param aliases Storage aliases
     * @param name Repository name, as clients address it
     * @param key Immutable repository key: the directory of its data in its
     *  storage and its identity in the artifact index
     * @param cache Storages cache
     * @param metrics Whether storage metrics are enabled
     * @return Repository config
     */
    public static RepoConfig from(
        YamlMapping yaml,
        StorageByAlias aliases,
        String name,
        Key key,
        StoragesCache cache,
        boolean metrics
    ) {
        YamlMapping repoYaml = Objects.requireNonNull(
            yaml.yamlMapping("repo"), "Invalid repo configuration"
        );

        String type = repoYaml.string("type");
        if (Strings.isNullOrEmpty(type)) {
            throw new IllegalStateException("yaml repo.type is absent");
        }

        Storage storage = null;
        YamlNode storageNode = repoYaml.value("storage");
        if (storageNode != null) {
            // Direct storage without wrappers at THIS layer:
            // - No generic MicrometerStorage/LoggingStorage decorator around
            //   the outer Storage surface (exists/value/save/list/...) --
            //   that would re-add per-call overhead on the exact hot path
            //   WS1.1 built CachedBlobStorage's index to avoid (a metrics
            //   wrapper here cannot tell a zero-round-trip disk hit from a
            //   genuine blob-store call, so it would only add cost, not signal).
            // - No LoggingStorage (already bypassed, 2-50% overhead on writes)
            // Request-level logging and metrics still active via Vert.x HTTP.
            // WS1.6 instead meters the ACTUAL blob-store tier (S3 GET/HEAD/
            // PUT/DELETE/LIST count+latency+error/throttle) one layer lower,
            // in S3StorageFactory (MeteredBlobStore wraps the reference
            // BlobStore before CachedBlobStorage/cache.mode:index ever sees
            // it) plus CachedBlobStorage's own cache-tier gauges/counters
            // (disk hit ratio, eviction bytes, write-back queue depth) --
            // see docs/admin-guide/storage-backends.md.
            storage = new SubStorage(key, storage(cache, aliases, storageNode));
        }

        return new RepoConfig(repoYaml, name, key.string(), type, storage);
    }

    static Storage storage(StoragesCache storages, StorageByAlias aliases, YamlNode node) {
        final Storage res;
        if (node instanceof Scalar) {
            res = aliases.storage(storages, ((Scalar) node).value());
        } else if (node instanceof YamlMapping) {
            res = storages.storage((YamlMapping) node);
        } else {
            throw new IllegalStateException(
                String.format("Invalid storage config: %s", node)
            );
        }
        return res;
    }

    private final YamlMapping repoYaml;
    private final String name;
    private final String key;
    private final String type;
    private final Storage storage;

    /**
     * The repository's own tag refresh age once read: null until then, so
     * an invalid value is logged once per loaded config.
     */
    private final AtomicReference<Optional<Duration>> tagRefresh = new AtomicReference<>();

    /**
     * Set once the ignored {@code anonymous_write} of this config was logged.
     */
    private final AtomicBoolean writeIgnored = new AtomicBoolean();

    RepoConfig(YamlMapping repoYaml, String name, String type, Storage storage) {
        this(repoYaml, name, name, type, storage);
    }

    RepoConfig(YamlMapping repoYaml, String name, String key, String type, Storage storage) {
        this.repoYaml = repoYaml;
        this.name = name;
        this.key = key;
        this.type = type;
        this.storage = storage;
    }

    /**
     * Repository name.
     *
     * @return Name string.
     */
    public String name() {
        return this.name;
    }

    /**
     * Immutable repository key: the directory of the repository's data in
     * its storage and its identity in the artifact index. Equal to the name
     * until the repository is renamed.
     *
     * @return Repository key
     */
    public String repoKey() {
        return this.key;
    }

    /**
     * Repository type.
     * @return Async string of type
     */
    public String type() {
        return this.type;
    }

    /**
     * Repository port.
     *
     * @return Repository port.
     */
    public OptionalInt port() {
        return Stream.ofNullable(this.repoYaml().string("port"))
            .mapToInt(Integer::parseInt)
            .findFirst();
    }

    /**
     * Whether the configuration asks for HTTP/3 ({@code http3: true}). HTTP/3
     * is not available: the key is read only to warn that it is ignored, and
     * {@code http3_ssl} is never read.
     * @return True if so
     */
    public boolean http3Requested() {
        return Boolean.parseBoolean(this.repoYaml().string("http3"));
    }

    /**
     * Whether the repository's HTTP client settings ask for HTTP/3
     * ({@code http_client.http3: true}). HTTP/3 is not available: the key is
     * read only to warn that it is ignored.
     * @return True if so
     */
    public boolean http3ClientRequested() {
        final YamlMapping client = this.repoYaml().yamlMapping("http_client");
        return client != null && Boolean.parseBoolean(client.string("http3"));
    }

    /**
     * Repository path.
     * @return Async string of path
     */
    public String path() {
        return this.string("path");
    }

    /**
     * Repository URL.
     *
     * @return Async string of URL
     */
    public URL url() {
        final String str = this.string("url");
        try {
            return URI.create(str).toURL();
        } catch (final MalformedURLException ex) {
            throw new IllegalArgumentException(
                String.format("Failed to build URL from '%s'", str),
                ex
            );
        }
    }

    /**
     * Repository URL, if explicitly configured.
     *
     * <p>Unlike {@link #url()} this never throws: group repositories have no
     * {@code url:} key, and callers deriving a client-facing base must be able
     * to ask without handling an exception.</p>
     *
     * @return Configured URL, or empty
     */
    public Optional<String> urlOpt() {
        return this.stringOpt("url");
    }

    /**
     * Read maximum allowed Content-Length value for incoming requests.
     *
     * @return Maximum allowed value, empty if none specified.
     */
    public Optional<Long> contentLengthMax() {
        return this.stringOpt("content-length-max").map(Long::valueOf);
    }

    /**
     * Group members list (for *-group repositories).
     * The order of members defines resolution priority.
     *
     * @return List of member repository names or empty list if not specified.
     */
    public List<String> members() {
        final YamlSequence seq = this.repoYaml.yamlSequence("members");
        if (seq == null) {
            return Collections.emptyList();
        }
        final List<String> res = new ArrayList<>(seq.size());
        seq.forEach(node -> {
            if (node instanceof Scalar scalar) {
                res.add(scalar.value());
            } else {
                throw new IllegalStateException("`members` element is not scalar in group config");
            }
        });
        return res;
    }

    /**
     * Group member request timeout in seconds (for *-group repositories).
     * Controls how long to wait for each member repository to respond.
     *
     * @return Timeout in seconds, or empty if not specified (uses default).
     */
    public Optional<Long> groupMemberTimeout() {
        return this.stringOpt("member_timeout").map(Long::valueOf);
    }

    /**
     * A single remote configuration.
     * <p>Fails if there are more than one remote configs or no remotes specified.
     *
     * @return Remote configuration
     */
    public RemoteConfig remoteConfig() {
        final List<RemoteConfig> remotes = remotes();
        if (remotes.isEmpty()) {
            throw new IllegalArgumentException("No remotes specified");
        }
        if (remotes.size() > 1) {
            throw new IllegalArgumentException("Only one remote is allowed");
        }
        return remotes.getFirst();
    }

    /**
     * Remote configurations.
     *
     * @return List of remote configurations
     */
    public List<RemoteConfig> remotes() {
        YamlSequence seq = repoYaml.yamlSequence("remotes");
        if (seq != null) {
            List<RemoteConfig> res = new ArrayList<>(seq.size());
            seq.forEach(node -> {
                if (node instanceof YamlMapping mapping) {
                    res.add(RemoteConfig.form(mapping));
                } else {
                    throw new IllegalStateException("`remotes` element is not mapping in proxy config");
                }
            });
            res.sort((c1, c2) -> Integer.compare(c2.priority(), c1.priority()));
            return res;
        }
        return Collections.emptyList();
    }

    /**
     * Storage.
     * @return Async storage for repo
     */
    public Storage storage() {
        return this.storageOpt().orElseThrow(
            () -> new IllegalStateException("Storage is not configured")
        );
    }

    /**
     * Create storage if configured in given YAML.
     *
     * @return Async storage for repo
     */
    public Optional<Storage> storageOpt() {
        return Optional.ofNullable(this.storage);
    }

    /**
     * Custom repository configuration.
     *
     * @return Async custom repository config or Optional.empty
     */
    public Optional<YamlMapping> settings() {
        return Optional.ofNullable(this.repoYaml().yamlMapping("settings"));
    }

    /**
     * Group routing rules for directing requests to specific members
     * based on path prefix or pattern matching.
     *
     * @return List of routing rules or empty list if not specified.
     */
    public List<com.auto1.pantera.group.RoutingRule> routingRules() {
        final YamlSequence seq = this.repoYaml.yamlSequence("routing");
        if (seq == null) {
            return Collections.emptyList();
        }
        final List<com.auto1.pantera.group.RoutingRule> rules = new ArrayList<>(seq.size());
        seq.forEach(node -> {
            if (node instanceof YamlMapping mapping) {
                final String member = mapping.string("member");
                if (member == null || member.isEmpty()) {
                    throw new IllegalStateException("routing rule missing 'member' field");
                }
                final String prefix = mapping.string("prefix");
                final String pattern = mapping.string("pattern");
                if (prefix != null && !prefix.isEmpty()) {
                    rules.add(new com.auto1.pantera.group.RoutingRule.PathPrefix(member, prefix));
                } else if (pattern != null && !pattern.isEmpty()) {
                    rules.add(new com.auto1.pantera.group.RoutingRule.PathPattern(member, pattern));
                } else {
                    throw new IllegalStateException(
                        "routing rule for member '" + member
                            + "' must have 'prefix' or 'pattern'"
                    );
                }
            } else {
                throw new IllegalStateException("`routing` element is not mapping in group config");
            }
        });
        return rules;
    }

    /**
     * Per-repo cooldown window configured in this repository's YAML.
     * Present when the repo has {@code cooldown.duration} set (ISO-8601, e.g. {@code P30D}).
     * When present, this duration overrides the global and per-type cooldown settings.
     *
     * @return Cooldown duration if configured, empty otherwise
     */
    public Optional<Duration> cooldownDuration() {
        final YamlMapping cooldown = this.repoYaml().yamlMapping("cooldown");
        if (cooldown == null) {
            return Optional.empty();
        }
        final String duration = cooldown.string("duration");
        if (duration == null) {
            return Optional.empty();
        }
        return Optional.of(Duration.parse(duration));
    }

    /**
     * Whether published artifacts of this repository are immutable: an
     * existing artifact can never be overwritten. Flat {@code repo.immutable}
     * key; a missing key means {@code true}. Only an explicit {@code false}
     * (any case) makes the repository overwritable -- any other value keeps
     * the safe default. Database configs reach here through
     * {@code Json2Yaml}, so a JSON boolean arrives as the scalar
     * {@code true} / {@code false}.
     *
     * <p>{@code releaseImmutable} (the Maven-only key of 2.3.0 pre-releases)
     * is read as a deprecated alias, and only when {@code immutable} is
     * absent: {@code immutable} always wins when both are set.
     *
     * @return False only when {@code immutable: false} (or, without an
     *  {@code immutable} key, {@code releaseImmutable: false}) is configured
     */
    public boolean immutable() {
        final YamlMapping repo = this.repoYaml();
        String value = repo.string("immutable");
        if (value == null) {
            value = repo.string("releaseImmutable");
        }
        return !"false".equalsIgnoreCase(value);
    }

    /**
     * Tag refresh age of a docker-proxy repository: how long a cached image
     * tag is served before the upstream is asked again for its digest. Flat
     * {@code repo.tag_refresh_seconds} key, an integer of seconds in
     * {@code 0..31536000} ({@code 0} = every request). Database configs reach
     * here through {@code Json2Yaml}, so a JSON number arrives as a scalar.
     * The repository API refuses any other value on save; one that reaches
     * here anyway (a YAML file) is ignored with one WARN per loaded config,
     * and the global {@code docker_tag_refresh_seconds} setting applies.
     *
     * @return The repository's own age, or empty when the global setting applies
     */
    public Optional<Duration> tagRefresh() {
        final Optional<Duration> known = this.tagRefresh.get();
        if (known != null) {
            return known;
        }
        final YamlNode node = this.repoYaml().value(RepoConfig.TAG_REFRESH);
        final String raw;
        if (node instanceof Scalar scalar) {
            raw = scalar.value();
        } else if (node == null) {
            raw = null;
        } else {
            raw = node.toString();
        }
        final Optional<Duration> parsed = RepoConfig.tagRefreshSeconds(raw).map(Duration::ofSeconds);
        if (this.tagRefresh.compareAndSet(null, parsed) && raw != null && parsed.isEmpty()) {
            EcsLogger.warn("com.auto1.pantera.settings")
                .message(
                    String.format(
                        "Repository '%s' ignores %s '%s': not an integer from 0 to %d; "
                            + "the global docker_tag_refresh_seconds setting applies",
                        this.name, RepoConfig.TAG_REFRESH, raw, RepoConfig.TAG_REFRESH_MAX
                    )
                )
                .eventCategory("configuration")
                .eventAction("repository_config_invalid")
                .eventOutcome("failure")
                .field("event.reason", RepoConfig.TAG_REFRESH)
                .field("repository.name", this.name)
                .field("repository.type", this.type)
                .field("log.source", "application")
                .log();
        }
        return this.tagRefresh.get();
    }

    /**
     * Whether {@code anonymous_write} is on and in force: only a hosted
     * repository ({@link RepoKind}, the rule the repository API and the bulk
     * policy apply) takes it. The API refuses it on a proxy or a group; a
     * config that carries it anyway (a YAML file, a config saved before the
     * rule) is loaded with the flag ignored and one WARN per loaded config.
     *
     * @return True when uploads without credentials are allowed
     */
    public boolean anonymousWrite() {
        final String raw = this.repoYaml.string("anonymous_write");
        final boolean set = raw != null && Boolean.parseBoolean(raw);
        boolean res = set;
        if (set) {
            final YamlSequence remotes = this.repoYaml.yamlSequence("remotes");
            final RepoKind kind = RepoKind.of(
                this.type, remotes != null && !remotes.isEmpty()
            );
            if (kind != RepoKind.HOSTED) {
                res = false;
                if (this.writeIgnored.compareAndSet(false, true)) {
                    EcsLogger.warn("com.auto1.pantera.settings")
                        .message(
                            String.format(
                                "Repository '%s' ignores anonymous_write: it is a %s "
                                    + "repository and the flag is allowed on hosted ones only",
                                this.name, kind.name().toLowerCase(java.util.Locale.ROOT)
                            )
                        )
                        .eventCategory("configuration")
                        .eventAction("repository_config_invalid")
                        .eventOutcome("failure")
                        .field("event.reason", "anonymous_write_not_hosted")
                        .field("repository.name", this.name)
                        .field("repository.type", this.type)
                        .field("log.source", "application")
                        .log();
                }
            }
        }
        return res;
    }

    /**
     * Parse a {@code tag_refresh_seconds} value.
     *
     * @param raw Scalar value, or null when the key is absent
     * @return Seconds when the value is an integer in {@code 0..31536000}
     */
    private static Optional<Long> tagRefreshSeconds(final String raw) {
        Optional<Long> res = Optional.empty();
        if (raw != null) {
            try {
                final long seconds = Long.parseLong(raw.trim());
                if (seconds >= 0 && seconds <= RepoConfig.TAG_REFRESH_MAX) {
                    res = Optional.of(seconds);
                }
            } catch (final NumberFormatException ignored) {
                // not an integer: ignored, the global setting applies
            }
        }
        return res;
    }

    public Optional<HttpClientSettings> httpClientSettings() {
        final YamlMapping client = this.repoYaml().yamlMapping("http_client");
        return client != null ? Optional.of(HttpClientSettings.from(client)) : Optional.empty();
    }

    /**
     * Maven/Gradle {@code .asc} PGP signature verification (WS4-maven.1).
     * When {@code true}, a proxy fetch or hosted store of a primary artifact
     * with a detached signature is verified against the admin-managed
     * {@code pgp_keyring} before the primary is cached/persisted; an empty
     * keyring rejects every signed artifact (fail-closed). Default
     * {@code false} — byte-identical to pre-2.3.0 behaviour, no keyring
     * lookups occur.
     *
     * @return True when {@code .asc} verification is required for this repo
     */
    public boolean verifyPgp() {
        return Boolean.parseBoolean(this.repoYaml().string("verifyPgp"));
    }

    /**
     * Recognized {@code download-mode} values, used only to distinguish "not
     * configured" from "configured but unrecognized" for the warning logged
     * by {@link #downloadMode()} -- the parse itself ({@link
     * DownloadMode#from}) already defaults either case to {@link
     * DownloadMode#STREAM}.
     */
    private static final Set<String> VALID_DOWNLOAD_MODES = Set.of("redirect", "stream", "auto");

    /**
     * WS1.7 (spec {@code WS1-storage-for-scale.md} &sect;3.B2): this repo's
     * presigned-direct-download mode for redirect-eligible immutable byte
     * routes (Docker blob GET is the first wired case -- see
     * docker-adapter's {@code AstoDocker}). Default {@link
     * DownloadMode#STREAM}: byte-identical to pre-2.3.0 behaviour until an
     * operator opts in. Never applies to metadata routes -- those are never
     * wired to consult this at all, regardless of value.
     *
     * @return Configured download mode, defaulting to {@link
     *  DownloadMode#STREAM}.
     */
    public DownloadMode downloadMode() {
        final Optional<String> raw = this.stringOpt("download-mode");
        raw.filter(val -> !VALID_DOWNLOAD_MODES.contains(val.trim().toLowerCase(Locale.ROOT)))
            .ifPresent(val -> EcsLogger.warn("com.auto1.pantera.settings")
                .message("Unrecognized download-mode '" + val + "' for repo '" + this.name
                    + "'; defaulting to stream")
                .eventCategory("configuration")
                .eventAction("repo_config_invalid_value")
                .eventOutcome("failure")
                .field("repository.name", this.name)
                .field("log.source", "application")
                .log());
        return DownloadMode.from(raw.orElse(null));
    }

    /**
     * WS1.7: this repo's presigned-URL validity window, in seconds. Falls
     * back to {@link DownloadPolicy#DEFAULT_PRESIGN_TTL_SECONDS} when unset
     * or non-positive.
     *
     * @return Configured (or default) presign TTL, in seconds.
     */
    public long presignTtlSeconds() {
        return this.stringOpt("presign-ttl-seconds")
            .map(Long::parseLong)
            .filter(val -> val > 0)
            .orElse(DownloadPolicy.DEFAULT_PRESIGN_TTL_SECONDS);
    }

    /**
     * WS1.7: this repo's resolved download policy -- {@link #downloadMode()}
     * plus {@link #presignTtlSeconds()} -- ready to hand to a serving-side
     * {@code Docker}/route implementation that has opted into redirect
     * eligibility.
     *
     * @return Resolved download policy.
     */
    public DownloadPolicy downloadPolicy() {
        return new DownloadPolicy(this.downloadMode(), this.presignTtlSeconds());
    }

    /**
     * Repo part of YAML.
     *
     * @return Async YAML mapping
     */
    public YamlMapping repoYaml() {
        return repoYaml;
    }

    @Override
    public String toString() {
        return "RepoConfig{" +
            "name='" + name + '\'' +
            ", type='" + type + '\'' +
            '}';
    }

    /**
     * Reads string by key from repo part of YAML.
     *
     * @param key String key.
     * @return String value.
     */
    private String string(final String key) {
        return this.stringOpt(key).orElseThrow(
            () -> new IllegalStateException(String.format("yaml repo.%s is absent", key))
        );
    }

    /**
     * Reads string by key from repo part of YAML.
     *
     * @param key String key.
     * @return String value, empty if none present.
     */
    private Optional<String> stringOpt(final String key) {
        return Optional.ofNullable(this.repoYaml().string(key));
    }
}
