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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.metadata.VersionComparators;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import javax.json.JsonString;
import javax.json.JsonValue;

/**
 * Versions list of a provider or a module, filtered by cooldown. The list is
 * fetched from the registry through {@link RegistryClient} and nothing is
 * stored. A version the registry gives no release date stays; one whose date
 * the registry could not give now (its v2 call failed) is removed unless it
 * is stored (admitted earlier, as for a download). Of the
 * versions released inside the cooldown window the newest fifty are
 * evaluated, a blocked one is removed, and any younger version beyond those
 * fifty is removed without evaluation, so a long list never lets a fresh
 * release through. While cooldown cannot check a version the list decides by
 * the date alone ({@link CooldownVerdicts#listHides}): a version inside the
 * window is removed, and a list that ends empty that way says so with
 * {@code X-Pantera-Cooldown: unavailable}. The answer keeps the registry's JSON with only the
 * {@code versions} arrays filtered. When every version is removed the answer
 * is 403 with {@code X-Pantera-Cooldown: all-blocked}.
 *
 * @since 2.2.21
 */
public final class VersionsSlice implements Slice {

    /**
     * Repository type of cooldown requests.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Number of newest versions inside the window evaluated per list.
     */
    private static final int MAX_EVALUATED = 50;

    /**
     * What a list is of.
     *
     * @since 2.2.21
     */
    public enum Kind {
        /**
         * Providers: {@code /v1/providers/{ns}/{type}/versions}.
         */
        PROVIDER,
        /**
         * Modules: {@code /v1/modules/{ns}/{name}/{provider}/versions}.
         */
        MODULE
    }

    /**
     * Registry.
     */
    private final RegistryClient client;

    /**
     * Cooldown.
     */
    private final CooldownService cooldown;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Kind of list.
     */
    private final Kind kind;

    /**
     * Cooldown window in force; zero when cooldown is off.
     */
    private final Supplier<Duration> window;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Storage of the cache, where stored versions are; empty when none.
     */
    private final Optional<Storage> storage;

    /**
     * Ctor.
     * @param client Registry
     * @param cooldown Cooldown
     * @param rname Repository name
     * @param kind Kind of list
     * @param window Cooldown window in force, zero or negative when cooldown is off
     * @param clock Clock
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public VersionsSlice(
        final RegistryClient client, final CooldownService cooldown, final String rname,
        final Kind kind, final Supplier<Duration> window, final Clock clock
    ) {
        this(client, cooldown, rname, kind, window, clock, Optional.empty());
    }

    /**
     * Ctor.
     * @param client Registry
     * @param cooldown Cooldown
     * @param rname Repository name
     * @param kind Kind of list
     * @param window Cooldown window in force, zero or negative when cooldown is off
     * @param clock Clock
     * @param storage Storage of the cache
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    public VersionsSlice(
        final RegistryClient client, final CooldownService cooldown, final String rname,
        final Kind kind, final Supplier<Duration> window, final Clock clock,
        final Storage storage
    ) {
        this(client, cooldown, rname, kind, window, clock, Optional.of(storage));
    }

    /**
     * Ctor.
     * @param client Registry
     * @param cooldown Cooldown
     * @param rname Repository name
     * @param kind Kind of list
     * @param window Cooldown window in force, zero or negative when cooldown is off
     * @param clock Clock
     * @param storage Storage of the cache, empty when none
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private VersionsSlice(
        final RegistryClient client, final CooldownService cooldown, final String rname,
        final Kind kind, final Supplier<Duration> window, final Clock clock,
        final Optional<Storage> storage
    ) {
        this.storage = storage;
        this.client = client;
        this.cooldown = cooldown;
        this.rname = rname;
        this.kind = kind;
        this.window = window;
        this.clock = clock;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext ctx = new AuditContext(headers);
        final String user = VersionsSlice.user(headers);
        final String[] seg = line.uri().getPath().split("/");
        final String artifact;
        final CompletableFuture<RegistryClient.Listing<Dated>> listing;
        final Stored stored;
        try {
            if (this.kind == Kind.PROVIDER) {
                artifact = TerraformArtifact.provider(seg[3], seg[4]);
                stored = new Stored(
                    // TerraformArtifact.providerDirectory without the version
                    new Key.From("providers", artifact),
                    version -> new Key.From(
                        TerraformArtifact.providerDirectory(seg[3], seg[4], version),
                        TerraformArtifact.providerShasums(seg[4], version)
                    )
                );
                listing = this.client.providerListing(seg[3], seg[4]).thenApply(
                    lst -> new RegistryClient.Listing<>(
                        lst.body(),
                        lst.versions().stream()
                            .map(ver -> new Dated(ver.version(), ver.released())).toList(),
                        lst.dated()
                    )
                );
            } else {
                artifact = TerraformArtifact.module(seg[3], seg[4], seg[5]);
                final Key dir = new Key.From(
                    TerraformArtifact.moduleDirectory(
                        seg[3].toLowerCase(Locale.ROOT), seg[4].toLowerCase(Locale.ROOT),
                        seg[5].toLowerCase(Locale.ROOT)
                    )
                );
                stored = new Stored(dir, version -> new Key.From(dir, version + ".tar.gz"));
                listing = this.client.moduleListing(seg[3], seg[4], seg[5]).thenApply(
                    lst -> new RegistryClient.Listing<>(
                        lst.body(),
                        lst.versions().stream()
                            .map(ver -> new Dated(ver.version(), ver.released())).toList(),
                        lst.dated()
                    )
                );
            }
        } catch (final IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(VersionsSlice.notFound(headers));
        }
        return listing.thenCompose(
            lst -> this.filtered(lst, artifact, user, ctx, headers, stored)
        ).handle(
            (rsp, err) -> {
                final Response result;
                if (err == null) {
                    result = rsp;
                } else if (VersionsSlice.invalid(err)) {
                    result = VersionsSlice.notFound(headers);
                } else {
                    result = new UpstreamMiss(
                        VersionsSlice.LOGGER, this.rname, line.uri().getPath(), headers
                    ).failed(err, "Registry versions list");
                }
                return result;
            }
        );
    }

    /**
     * Filter a list and answer.
     * @param lst Registry's answer
     * @param artifact Artifact name
     * @param user Requesting user
     * @param ctx Audit context
     * @param headers Request headers
     * @param stored Where the stored versions are
     * @return Answer
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private CompletableFuture<Response> filtered(
        final RegistryClient.Listing<Dated> lst, final String artifact, final String user,
        final AuditContext ctx, final Headers headers, final Stored stored
    ) {
        final Duration span = this.window.get();
        final CompletableFuture<Response> result;
        if (span == null || span.isZero() || span.isNegative()) {
            AuditLogger.resolution(ctx, VersionsSlice.TYPE, this.rname, artifact, user, null);
            result = CompletableFuture.completedFuture(VersionsSlice.json(lst.body().toString()));
        } else {
            final Instant now = this.clock.instant();
            final Instant cutoff = now.minus(span);
            final Set<String> removed = new HashSet<>();
            final List<String> young = new ArrayList<>(0);
            final List<String> unreadable = new ArrayList<>(0);
            final Map<String, Instant> dates = new HashMap<>(0);
            final AtomicBoolean unchecked = new AtomicBoolean();
            for (final Dated ver : lst.versions()) {
                if (ver.released().isEmpty()) {
                    // No date at all stays; a date the registry could not
                    // give now is one cooldown cannot check: kept only when
                    // the version is stored.
                    if (!lst.dated()) {
                        unreadable.add(ver.version());
                    }
                } else if (ver.released().get().isAfter(cutoff)) {
                    young.add(ver.version());
                    dates.put(ver.version(), ver.released().get());
                }
            }
            young.sort(VersionComparators.semver().reversed());
            final List<String> asked = young.size() > VersionsSlice.MAX_EVALUATED
                ? young.subList(0, VersionsSlice.MAX_EVALUATED) : young;
            removed.addAll(young.subList(asked.size(), young.size()));
            final List<CompletableFuture<Boolean>> blocks = new ArrayList<>(asked.size());
            for (final String version : asked) {
                blocks.add(
                    this.blocked(artifact, version, dates.get(version), user, now, span, unchecked)
                );
            }
            // Which of them are stored: one listing of the package's
            // directory, asked only while the dates cannot be read.
            final CompletableFuture<Set<String>> held;
            if (unreadable.isEmpty() || this.storage.isEmpty()) {
                held = CompletableFuture.completedFuture(Set.of());
            } else {
                held = this.storage.get().list(stored.dir()).thenApply(
                    keys -> keys.stream().map(Key::string)
                        .collect(java.util.stream.Collectors.toSet())
                ).exceptionally(err -> Set.of());
            }
            final List<CompletableFuture<?>> all = new ArrayList<>(blocks);
            all.add(held);
            result = CompletableFuture.allOf(all.toArray(new CompletableFuture[0]))
                .thenApply(
                    none -> {
                        for (int idx = 0; idx < asked.size(); idx = idx + 1) {
                            if (blocks.get(idx).join()) {
                                removed.add(asked.get(idx));
                            }
                        }
                        final Set<String> keys = held.join();
                        for (final String version : unreadable) {
                            if (!keys.contains(stored.key().apply(version).string())) {
                                removed.add(version);
                                unchecked.set(true);
                            }
                        }
                        return this.answer(
                            lst, removed, artifact, user, ctx, headers, unchecked.get()
                        );
                    }
                );
        }
        return result;
    }

    /**
     * Answer with the removed versions left out.
     * @param lst Registry's answer
     * @param removed Versions to remove
     * @param artifact Artifact name
     * @param user Requesting user
     * @param ctx Audit context
     * @param headers Request headers
     * @param unchecked Whether cooldown could not check a version of the list
     * @return Answer
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private Response answer(
        final RegistryClient.Listing<Dated> lst, final Set<String> removed,
        final String artifact, final String user, final AuditContext ctx,
        final Headers headers, final boolean unchecked
    ) {
        final List<String> gone = removed.stream()
            .sorted(VersionComparators.semver()).toList();
        AuditLogger.resolution(
            ctx, VersionsSlice.TYPE, this.rname, artifact, user, gone.isEmpty() ? null : gone
        );
        final Response result;
        final boolean none = lst.versions().stream()
            .allMatch(ver -> removed.contains(ver.version()));
        if (none && !lst.versions().isEmpty()) {
            final String why;
            if (unchecked) {
                why = CooldownVerdicts.REASON;
            } else {
                why = "cooldown_active";
            }
            RequestReasons.instance().note(headers, why);
            EcsLogger.info(VersionsSlice.LOGGER)
                .message("Every version of the list is hidden by cooldown")
                .eventCategory("web")
                .eventAction("list_filter")
                .eventOutcome("failure")
                .field("event.reason", why)
                .field("repository.name", this.rname)
                .field("package.name", artifact)
                .field("log.source", "application")
                .log();
            result = ResponseBuilder.forbidden()
                .header("X-Pantera-Cooldown", CooldownVerdicts.allHidden(unchecked))
                .textBody(
                    String.format(
                        "All versions of '%s' are under cooldown; no versions available.",
                        artifact
                    )
                ).build();
        } else {
            result = VersionsSlice.json(VersionsSlice.without(lst.body(), removed).toString());
        }
        return result;
    }

    /**
     * Whether a version is removed. A failed or unchecked evaluation decides
     * by the release date alone: the version is inside the window, so it is
     * not offered.
     * @param artifact Artifact name
     * @param version Version
     * @param released Release date
     * @param user Requesting user
     * @param now Now
     * @param span Cooldown window in force
     * @param unchecked Set when cooldown could not check the version
     * @return True when it must be removed
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private CompletableFuture<Boolean> blocked(
        final String artifact, final String version, final Instant released,
        final String user, final Instant now, final Duration span,
        final AtomicBoolean unchecked
    ) {
        return this.cooldown.evaluateWithKnownDate(
            new CooldownRequest(
                VersionsSlice.TYPE, this.rname, artifact, version, user, now
            ),
            Optional.of(released)
        ).exceptionally(
            err -> {
                EcsLogger.warn(VersionsSlice.LOGGER)
                    .message("Cooldown evaluation failed, the version is judged by its release date")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("repository.name", this.rname)
                    .field("package.name", artifact)
                    .field("package.version", version)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return CooldownResult.unchecked();
            }
        ).thenCompose(
            res -> CooldownVerdicts.listHides(
                CooldownVerdicts.noted(res, unchecked),
                () -> CompletableFuture.completedFuture(Optional.of(released)), span, now
            )
        );
    }

    /**
     * The registry's answer without some versions. An entry with no version
     * name is dropped as well.
     * @param body Answer
     * @param removed Versions to remove
     * @return Filtered answer
     */
    private static JsonObject without(final JsonObject body, final Set<String> removed) {
        final JsonObjectBuilder out = Json.createObjectBuilder();
        for (final Map.Entry<String, JsonValue> entry : body.entrySet()) {
            final JsonValue val = entry.getValue();
            if ("versions".equals(entry.getKey())
                && val.getValueType() == JsonValue.ValueType.ARRAY) {
                out.add(entry.getKey(), VersionsSlice.keep(val.asJsonArray(), removed));
            } else if ("modules".equals(entry.getKey())
                && val.getValueType() == JsonValue.ValueType.ARRAY) {
                final JsonArrayBuilder mods = Json.createArrayBuilder();
                for (final JsonValue mod : val.asJsonArray()) {
                    if (mod.getValueType() == JsonValue.ValueType.OBJECT) {
                        mods.add(VersionsSlice.without(mod.asJsonObject(), removed));
                    } else {
                        mods.add(mod);
                    }
                }
                out.add(entry.getKey(), mods);
            } else {
                out.add(entry.getKey(), val);
            }
        }
        return out.build();
    }

    /**
     * Entries of a versions array that are not removed.
     * @param arr Array
     * @param removed Versions to remove
     * @return Array
     */
    private static JsonArray keep(final JsonArray arr, final Set<String> removed) {
        final JsonArrayBuilder out = Json.createArrayBuilder();
        for (final JsonValue item : arr) {
            if (item.getValueType() == JsonValue.ValueType.OBJECT
                && item.asJsonObject().get("version") instanceof JsonString name
                && !removed.contains(name.getString())) {
                out.add(item);
            }
        }
        return out.build();
    }

    /**
     * Whether a failure is an invalid path segment.
     * @param err Failure
     * @return True for an {@link IllegalArgumentException}
     */
    private static boolean invalid(final Throwable err) {
        Throwable cur = err;
        boolean found = false;
        for (int depth = 0; cur != null && depth < 8 && !found; depth = depth + 1) {
            found = cur instanceof IllegalArgumentException;
            cur = cur.getCause();
        }
        return found;
    }

    /**
     * Login of the request, {@code anonymous} without credentials.
     * @param headers Request headers
     * @return User name
     */
    private static String user(final Headers headers) {
        final String login = new Login(headers).getValue();
        return ArtifactEvent.DEF_OWNER.equals(login) ? "anonymous" : login;
    }

    private static Response json(final String text) {
        return ResponseBuilder.ok()
            .header("Content-Type", "application/json")
            .body(text.getBytes(StandardCharsets.UTF_8))
            .build();
    }

    private static Response notFound(final Headers headers) {
        RequestReasons.instance().note(headers, "not_found");
        return ResponseBuilder.notFound().build();
    }

    /**
     * A version and its release date.
     * @param version Version
     * @param released Release date
     */
    private record Dated(String version, Optional<Instant> released) { }

    /**
     * Where the stored versions of a list are.
     *
     * @param dir Directory of the package in the cache storage
     * @param key Storage key whose presence says a version is stored
     */
    private record Stored(Key dir, Function<String, Key> key) {
    }
}
