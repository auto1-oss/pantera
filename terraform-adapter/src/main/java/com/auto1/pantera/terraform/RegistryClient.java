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
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.UpstreamStatusException;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import hu.akarnokd.rxjava2.interop.SingleInterop;
import io.reactivex.Flowable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonException;
import javax.json.JsonObject;
import javax.json.JsonReader;
import javax.json.JsonString;
import javax.json.JsonValue;

/**
 * Client of an upstream Terraform or OpenTofu registry: versions, download
 * answers and release dates.
 *
 * <p>Every path segment is validated before a URL is built; an invalid one
 * raises {@link IllegalArgumentException}. A non-2xx answer of the registry
 * fails the future with {@link UpstreamStatusException} and a failed call
 * with the underlying error, both for
 * {@link com.auto1.pantera.http.cache.UpstreamMiss#failed} to map. A body that
 * is too large or not the expected JSON fails with {@link IOException}.
 * Release dates of the registry's v2 API, and the dates of a provider's
 * versions list ({@link #providerReleases}, in a cache of their own), are
 * cached per package for ten minutes. A registry that answers the v2 call
 * with 404 or 410 has no dates to give: its versions have none. A v2 call
 * that failed otherwise leaves the dates unknown ({@link Listing#dated()} is
 * false, {@link #providerRelease} fails with {@link DatesUnavailable}) and is
 * not cached beyond sixty seconds.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
public final class RegistryClient {

    /**
     * A versions list: the registry's JSON answer and its parsed versions.
     * @param body The answer as received
     * @param versions Versions in the registry's order, dated where known
     * @param dated Whether the release dates could be read: when false, a
     *  version without a date has one the registry could not give now
     * @param <T> Version type
     * @since 2.2.21
     */
    public record Listing<T>(JsonObject body, List<T> versions, boolean dated) {

        /**
         * A list whose dates were read.
         * @param body The answer as received
         * @param versions Versions in the registry's order, dated where known
         */
        public Listing(final JsonObject body, final List<T> versions) {
            this(body, versions, true);
        }
    }

    /**
     * The registry could not give the release dates of a package now (its
     * v2 call failed): a version's date is unknown, not absent.
     * @since 2.2.21
     */
    public static final class DatesUnavailable extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         * @param pkg Package whose dates are unavailable
         */
        DatesUnavailable(final String pkg) {
            super("Release dates of " + pkg + " cannot be read from the registry now");
        }
    }

    /**
     * Release dates of a provider's versions list.
     * @param known Dates by version; an undated version is absent
     * @param dated Whether the dates could be read
     */
    private record Releases(Map<String, Instant> known, boolean dated) { }

    /**
     * Where a module version's archive is, as the registry answered.
     * @param location The registry's {@code X-Terraform-Get} or JSON
     *  {@code location}, as given: a go-getter source, or a URL that may be
     *  relative to {@code request}
     * @param request URL of the download request at the registry
     * @param noContent Whether the registry answered 204 (Terraform's
     *  registry), not 200 with a JSON body (OpenTofu's)
     * @since 2.2.21
     */
    public record ModuleLocation(String location, URI request, boolean noContent) { }

    /**
     * Largest JSON body read from a registry.
     */
    static final int MAX_JSON = 16 * 1024 * 1024;

    /**
     * How long v2 answers are kept.
     */
    private static final Duration V2_TTL = Duration.ofMinutes(10);

    /**
     * How long a failed v2 call is remembered.
     */
    private static final Duration FAIL_TTL = Duration.ofSeconds(60);

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Namespace, type, name and provider.
     */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    /**
     * Version.
     */
    private static final Pattern VERSION =
        Pattern.compile("[0-9A-Za-z][0-9A-Za-z.+-]{0,127}");

    /**
     * Operating system and architecture.
     */
    private static final Pattern PLATFORM = Pattern.compile("[a-z0-9_]{1,32}");

    /**
     * Hex SHA-256.
     */
    private static final Pattern SHA256 = Pattern.compile("[0-9A-Fa-f]{64}");

    /**
     * Registry.
     */
    private final Slice upstream;

    /**
     * Registry base URL, for relative references and the scheme rule.
     */
    private final URI base;

    /**
     * Release dates by package.
     */
    private final AsyncCache<String, Map<String, Instant>> dates;

    /**
     * Packages whose v2 call failed lately.
     */
    private final Cache<String, Boolean> failed;

    /**
     * Release dates of providers' versions lists, by provider. A cache of
     * its own: a load reads the v2 dates through {@link #dates}, and a
     * Caffeine load must not touch other entries of its own cache.
     */
    private final AsyncCache<String, Releases> releases;

    /**
     * Ctor for registry.terraform.io only; use the 3-arg form for any other
     * registry.
     * @param upstream Slice of the registry
     * @param clock Clock of the date cache
     */
    public RegistryClient(final Slice upstream, final Clock clock) {
        this(upstream, clock, URI.create("https://registry.terraform.io"));
    }

    /**
     * Ctor.
     * @param upstream Slice of the registry
     * @param clock Clock of the date cache
     * @param base URL the slice reaches; relative URLs in answers resolve
     *  against it, and {@code http} URLs are accepted only when it is
     *  {@code http} itself
     */
    public RegistryClient(final Slice upstream, final Clock clock, final URI base) {
        this.upstream = upstream;
        this.base = base;
        this.dates = Caffeine.newBuilder()
            .ticker(() -> clock.millis() * 1_000_000L)
            .expireAfterWrite(RegistryClient.V2_TTL)
            .maximumSize(10_000L)
            .buildAsync();
        this.failed = Caffeine.newBuilder()
            .ticker(() -> clock.millis() * 1_000_000L)
            .expireAfterWrite(RegistryClient.FAIL_TTL)
            .maximumSize(10_000L)
            .build();
        this.releases = Caffeine.newBuilder()
            .ticker(() -> clock.millis() * 1_000_000L)
            .expireAfterWrite(RegistryClient.V2_TTL)
            .maximumSize(10_000L)
            .buildAsync();
    }

    /**
     * Versions of a provider.
     * @param ns Namespace
     * @param type Type
     * @return Versions in the registry's order
     */
    public CompletableFuture<List<ProviderVersion>> providerVersions(
        final String ns, final String type
    ) {
        return this.providerListing(ns, type).thenApply(Listing::versions);
    }

    /**
     * Versions list of a provider as the registry answered it, with the
     * parsed and dated versions.
     * @param ns Namespace
     * @param type Type
     * @return The answer and its versions in the registry's order
     */
    public CompletableFuture<Listing<ProviderVersion>> providerListing(
        final String ns, final String type
    ) {
        RegistryClient.name(ns);
        RegistryClient.name(type);
        final String path = String.format("/v1/providers/%s/%s/versions", ns, type);
        return this.json(path).thenCompose(
            body -> {
                final List<ProviderVersion> raw = RegistryClient.providers(body);
                final CompletableFuture<Listing<ProviderVersion>> result;
                if (raw.stream().allMatch(ver -> ver.released().isPresent())) {
                    result = CompletableFuture.completedFuture(new Listing<>(body, raw));
                } else {
                    result = this.datesOf(
                        String.format("p:%s/%s", lower(ns), lower(type)),
                        String.format("/v2/providers/%s/%s?include=provider-versions", ns, type),
                        "provider-versions"
                    ).thenApply(
                        known -> new Listing<>(
                            body,
                            raw.stream().map(
                                ver -> ver.released().isPresent() ? ver : new ProviderVersion(
                                    ver.version(), ver.protocols(), ver.platforms(),
                                    known.map(dates -> dates.get(ver.version()))
                                )
                            ).toList(),
                            known.isPresent()
                        )
                    );
                }
                return result;
            }
        );
    }

    /**
     * Release dates of a provider's versions, as its versions list gives
     * them (see {@link #providerListing}), cached for ten minutes per
     * provider: the download answer of a version needs its date on every
     * request. A failed listing is not cached, and neither are dates built
     * while the provider's v2 call was failing: those are the undated
     * fallback, kept only as long as the failure is (sixty seconds).
     * @param ns Namespace
     * @param type Type
     * @return Dates by version; an undated version is absent
     */
    public CompletableFuture<Map<String, Instant>> providerReleases(
        final String ns, final String type
    ) {
        return this.releases(ns, type).thenApply(Releases::known);
    }

    /**
     * Release date of a provider version, as its versions list gives it
     * (see {@link #providerReleases}).
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @return The date; empty when the version has none; fails with
     *  {@link DatesUnavailable} when the version has no date while the
     *  registry could not give its dates
     */
    public CompletableFuture<Optional<Instant>> providerRelease(
        final String ns, final String type, final String version
    ) {
        return this.releases(ns, type).thenCompose(
            found -> {
                final Optional<Instant> date = Optional.ofNullable(found.known().get(version));
                final CompletableFuture<Optional<Instant>> res;
                if (date.isEmpty() && !found.dated()) {
                    res = CompletableFuture.failedFuture(
                        new DatesUnavailable(String.format("%s/%s", ns, type))
                    );
                } else {
                    res = CompletableFuture.completedFuture(date);
                }
                return res;
            }
        );
    }

    /**
     * Release dates of a provider's versions, cached as
     * {@link #providerReleases} says.
     * @param ns Namespace
     * @param type Type
     * @return Dates, and whether they could be read
     */
    private CompletableFuture<Releases> releases(final String ns, final String type) {
        RegistryClient.name(ns);
        RegistryClient.name(type);
        final String key = String.format("%s/%s", lower(ns), lower(type));
        final CompletableFuture<Releases> loaded = this.releases.get(
            key,
            (none, exec) -> this.providerListing(ns, type).thenApply(
                listing -> {
                    final Map<String, Instant> res = new HashMap<>(0);
                    for (final ProviderVersion ver : listing.versions()) {
                        ver.released().ifPresent(when -> res.put(ver.version(), when));
                    }
                    return new Releases(res, listing.dated());
                }
            )
        );
        return loaded.whenComplete(
            (found, err) -> {
                if (err == null && !found.dated()) {
                    this.releases.asMap().remove(key, loaded);
                }
            }
        );
    }

    /**
     * Download answer of a provider package.
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @param os Operating system
     * @param arch Architecture
     * @return The answer, empty when it is unusable (missing fields, URL not
     *  allowed)
     */
    public CompletableFuture<Optional<DownloadInfo>> providerDownload(
        final String ns, final String type, final String version,
        final String os, final String arch
    ) {
        RegistryClient.name(ns);
        RegistryClient.name(type);
        RegistryClient.version(version);
        RegistryClient.platform(os);
        RegistryClient.platform(arch);
        final String path = String.format(
            "/v1/providers/%s/%s/%s/download/%s/%s", ns, type, version, os, arch
        );
        return this.json(path).thenApply(body -> this.download(body, path));
    }

    /**
     * Versions of a module.
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @return Versions in the registry's order
     */
    public CompletableFuture<List<ModuleVersion>> moduleVersions(
        final String ns, final String name, final String provider
    ) {
        return this.moduleListing(ns, name, provider).thenApply(Listing::versions);
    }

    /**
     * Versions list of a module as the registry answered it, with the parsed
     * and dated versions.
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @return The answer and its versions in the registry's order
     */
    public CompletableFuture<Listing<ModuleVersion>> moduleListing(
        final String ns, final String name, final String provider
    ) {
        RegistryClient.name(ns);
        RegistryClient.name(name);
        RegistryClient.name(provider);
        final String path = String.format("/v1/modules/%s/%s/%s/versions", ns, name, provider);
        return this.json(path).thenCompose(
            body -> {
                final List<ModuleVersion> raw = new ArrayList<>(0);
                for (final JsonValue module : RegistryClient.array(body, "modules")) {
                    if (module.getValueType() == JsonValue.ValueType.OBJECT) {
                        for (final JsonValue ver : RegistryClient.array(
                            module.asJsonObject(), "versions"
                        )) {
                            RegistryClient.text(ver, "version").ifPresent(
                                id -> raw.add(
                                    new ModuleVersion(
                                        id,
                                        RegistryClient.text(ver, "discovered")
                                            .flatMap(RegistryClient::instant)
                                    )
                                )
                            );
                        }
                    }
                }
                final CompletableFuture<Listing<ModuleVersion>> result;
                if (raw.stream().allMatch(ver -> ver.released().isPresent())) {
                    result = CompletableFuture.completedFuture(new Listing<>(body, raw));
                } else {
                    result = this.datesOf(
                        String.format("m:%s/%s/%s", lower(ns), lower(name), lower(provider)),
                        String.format(
                            "/v2/modules/%s/%s/%s?include=module-versions", ns, name, provider
                        ),
                        "module-versions"
                    ).thenApply(
                        known -> new Listing<>(
                            body,
                            raw.stream().map(
                                ver -> ver.released().isPresent() ? ver : new ModuleVersion(
                                    ver.version(),
                                    known.map(dates -> dates.get(ver.version()))
                                )
                            ).toList(),
                            known.isPresent()
                        )
                    );
                }
                return result;
            }
        );
    }

    /**
     * Where a module version's archive is.
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @param version Version
     * @return The registry's location, empty when it gave none
     */
    public CompletableFuture<Optional<String>> moduleLocation(
        final String ns, final String name, final String provider, final String version
    ) {
        return this.moduleDownload(ns, name, provider, version)
            .thenApply(found -> found.map(ModuleLocation::location));
    }

    /**
     * The download answer of a module version: where its archive is, and how
     * the registry said it.
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @param version Version
     * @return The registry's location, empty when it gave none
     */
    public CompletableFuture<Optional<ModuleLocation>> moduleDownload(
        final String ns, final String name, final String provider, final String version
    ) {
        RegistryClient.name(ns);
        RegistryClient.name(name);
        RegistryClient.name(provider);
        RegistryClient.version(version);
        final String path = String.format(
            "/v1/modules/%s/%s/%s/%s/download", ns, name, provider, version
        );
        final URI request = URI.create(this.base.toString().replaceAll("/+$", "") + path);
        return this.get(path).thenCompose(
            res -> {
                final boolean none = res.status().code() == 204;
                final List<String> header = res.headers().values("X-Terraform-Get");
                final CompletableFuture<Optional<String>> result;
                if (header.isEmpty()) {
                    result = RegistryClient.read(res.body()).thenApply(
                        bytes -> bytes.length == 0
                            ? Optional.<String>empty()
                            : RegistryClient.object(bytes)
                                .getOrDefault("location", JsonValue.NULL) instanceof JsonString str
                                ? Optional.of(str.getString()) : Optional.<String>empty()
                    );
                } else {
                    result = res.body().discard().thenApply(
                        nothing -> Optional.of(header.get(0))
                    );
                }
                return result.thenApply(
                    found -> found.map(location -> new ModuleLocation(location, request, none))
                );
            }
        );
    }

    /**
     * Release dates of a package, from the registry's v2 API.
     * @param key Cache key
     * @param path Request path
     * @param kind Type of the included entries
     * @return Dates by version (none from a registry that answers 404 or 410:
     *  it has no dates); empty when the registry could not tell
     */
    private CompletableFuture<Optional<Map<String, Instant>>> datesOf(
        final String key, final String path, final String kind
    ) {
        if (this.failed.getIfPresent(key) != null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return this.dates.get(
            key,
            (none, exec) -> this.json(path).exceptionally(
                err -> {
                    // A registry without the v2 API gives no dates at all:
                    // an answer, cached as one.
                    if (RegistryClient.absent(err)) {
                        return Json.createObjectBuilder().build();
                    }
                    throw new java.util.concurrent.CompletionException(err);
                }
            ).thenApply(
                body -> {
                    final Map<String, Instant> res = new HashMap<>(0);
                    for (final JsonValue inc : RegistryClient.array(body, "included")) {
                        if (inc.getValueType() == JsonValue.ValueType.OBJECT
                            && RegistryClient.text(inc, "type").filter(kind::equals).isPresent()) {
                            final JsonValue attrs = inc.asJsonObject()
                                .getOrDefault("attributes", JsonValue.NULL);
                            final Optional<String> ver = RegistryClient.text(attrs, "version");
                            final Optional<Instant> when = RegistryClient.text(
                                attrs, "published-at"
                            ).flatMap(RegistryClient::instant);
                            if (ver.isPresent() && when.isPresent()) {
                                res.put(ver.get(), when.get());
                            }
                        }
                    }
                    return res;
                }
            )
        ).handle(
            (res, err) -> {
                final Optional<Map<String, Instant>> result;
                if (err == null) {
                    result = Optional.of(res);
                } else {
                    this.failed.put(key, Boolean.TRUE);
                    EcsLogger.warn(RegistryClient.LOGGER)
                        .message("Release dates unavailable; cooldown cannot check the undated versions")
                        .eventCategory("web")
                        .eventAction("registry_dates")
                        .eventOutcome("failure")
                        .field("url.path", path.substring(0, path.indexOf('?')))
                        .error(err)
                        .log();
                    result = Optional.empty();
                }
                return result;
            }
        );
    }

    /**
     * Whether a failed call is the registry's "not found": 404 or 410.
     * @param err Failure
     * @return True when the registry answered 404 or 410
     */
    private static boolean absent(final Throwable err) {
        Throwable cause = err;
        while (cause instanceof java.util.concurrent.CompletionException
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause instanceof UpstreamStatusException status
            && (status.status() == 404 || status.status() == 410);
    }

    /**
     * Parse the download answer.
     * @param body Answer
     * @param path Request path
     * @return Info or empty
     */
    private Optional<DownloadInfo> download(final JsonObject body, final String path) {
        final String prefix = this.base.toString().replaceAll("/+$", "");
        final URI request = URI.create(prefix + path);
        Optional<DownloadInfo> result = Optional.empty();
        final Optional<String> file = RegistryClient.text(body, "filename")
            .filter(RegistryClient::bareName);
        final Optional<URI> pkg = this.url(body, "download_url", request);
        final Optional<URI> sums = this.url(body, "shasums_url", request);
        final Optional<String> shasum = RegistryClient.text(body, "shasum")
            .filter(val -> RegistryClient.SHA256.matcher(val).matches())
            .map(RegistryClient::lower);
        final boolean signed = RegistryClient.text(body, "shasums_signature_url").isPresent();
        final Optional<URI> sig = this.url(body, "shasums_signature_url", request);
        if (file.isPresent() && pkg.isPresent() && sums.isPresent() && shasum.isPresent()
            && (sig.isPresent() || !signed)) {
            result = Optional.of(
                new DownloadInfo(
                    file.get(), pkg.get(), sums.get(), sig, shasum.get(),
                    RegistryClient.strings(body.get("protocols")),
                    RegistryClient.keys(body), body
                )
            );
        } else {
            EcsLogger.warn(RegistryClient.LOGGER)
                .message("Download answer of the registry is unusable")
                .eventCategory("web")
                .eventAction("registry_download")
                .eventOutcome("failure")
                .field("event.reason", "upstream_malformed")
                .field("url.path", path)
                .log();
        }
        return result;
    }

    /**
     * Absolute, allowed URL of a field.
     * @param body Answer
     * @param field Field
     * @param request URL of the request, for relative references
     * @return URL, empty when the field is missing, malformed or not allowed
     */
    private Optional<URI> url(final JsonObject body, final String field, final URI request) {
        Optional<URI> result = Optional.empty();
        final Optional<String> val = RegistryClient.text(body, field);
        if (val.isPresent()) {
            try {
                final URI resolved = request.resolve(val.get());
                final String scheme = resolved.getScheme() == null
                    ? "" : resolved.getScheme().toLowerCase(Locale.ROOT);
                final boolean allowed = "https".equals(scheme)
                    || "http".equals(scheme)
                    && "http".equalsIgnoreCase(this.base.getScheme());
                if (allowed && resolved.getHost() != null) {
                    result = Optional.of(resolved);
                }
            } catch (final IllegalArgumentException ignored) {
                result = Optional.empty();
            }
        }
        return result;
    }

    /**
     * GET a path of the registry and read a JSON object.
     * @param path Path with query
     * @return Body
     */
    private CompletableFuture<JsonObject> json(final String path) {
        return this.get(path).thenCompose(res -> RegistryClient.read(res.body()))
            .thenApply(RegistryClient::object);
    }

    /**
     * GET a path of the registry.
     * @param path Path with query
     * @return Successful answer; a failed one fails the future
     */
    private CompletableFuture<Response> get(final String path) {
        return this.upstream.response(
            new RequestLine(RqMethod.GET, path),
            Headers.from("Accept", "application/json"),
            Content.EMPTY
        ).thenCompose(
            res -> {
                final CompletableFuture<Response> result;
                if (res.status().success()) {
                    result = CompletableFuture.completedFuture(res);
                } else {
                    result = res.body().discard().handle((none, err) -> null)
                        .thenCompose(
                            none -> CompletableFuture.failedFuture(
                                new UpstreamStatusException(res.status().code(), res.headers())
                            )
                        );
                }
                return result;
            }
        );
    }

    /**
     * Read a body of at most {@link #MAX_JSON} bytes.
     * @param body Body
     * @return Bytes
     */
    private static CompletableFuture<byte[]> read(final Content body) {
        final CompletableFuture<byte[]> result;
        if (body.size().filter(size -> size > RegistryClient.MAX_JSON).isPresent()) {
            result = CompletableFuture.failedFuture(
                new IOException("Registry answer is larger than the limit")
            );
            body.discard();
        } else {
            result = Flowable.fromPublisher(body).collect(
                ByteArrayOutputStream::new,
                (out, buf) -> {
                    if (out.size() + buf.remaining() > RegistryClient.MAX_JSON) {
                        throw new IllegalStateException(
                            "Registry answer is larger than the limit"
                        );
                    }
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    out.write(bytes, 0, bytes.length);
                }
            ).map(ByteArrayOutputStream::toByteArray)
                .to(SingleInterop.get()).toCompletableFuture()
                .handle(
                    (bytes, err) -> {
                        if (err != null) {
                            body.discard();
                            throw new java.util.concurrent.CompletionException(
                                new IOException("Registry answer could not be read", err)
                            );
                        }
                        return bytes;
                    }
                );
        }
        return result;
    }

    /**
     * Parse a JSON object.
     * @param bytes Body
     * @return Object
     */
    private static JsonObject object(final byte[] bytes) {
        try (JsonReader reader = Json.createReader(
            new StringReader(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
        )) {
            return reader.readObject();
        } catch (final JsonException | IllegalStateException ex) {
            throw new java.util.concurrent.CompletionException(
                new IOException("Registry answer is not a JSON object", ex)
            );
        }
    }

    /**
     * Versions of a provider from the v1 list.
     * @param body List answer
     * @return Versions
     */
    private static List<ProviderVersion> providers(final JsonObject body) {
        final List<ProviderVersion> res = new ArrayList<>(0);
        for (final JsonValue val : RegistryClient.array(body, "versions")) {
            final Optional<String> ver = RegistryClient.text(val, "version");
            if (ver.isPresent()) {
                final JsonObject obj = val.asJsonObject();
                final List<Platform> platforms = new ArrayList<>(0);
                for (final JsonValue plat : RegistryClient.array(obj, "platforms")) {
                    final Optional<String> os = RegistryClient.text(plat, "os");
                    final Optional<String> arch = RegistryClient.text(plat, "arch");
                    if (os.isPresent() && arch.isPresent()) {
                        platforms.add(new Platform(os.get(), arch.get()));
                    }
                }
                res.add(
                    new ProviderVersion(
                        ver.get(), RegistryClient.strings(obj.get("protocols")), platforms,
                        RegistryClient.text(val, "discovered").flatMap(RegistryClient::instant)
                    )
                );
            }
        }
        return res;
    }

    /**
     * Signing keys of a download answer.
     * @param body Answer
     * @return Keys
     */
    private static List<SigningKey> keys(final JsonObject body) {
        final List<SigningKey> res = new ArrayList<>(0);
        final JsonValue signing = body.getOrDefault("signing_keys", JsonValue.NULL);
        if (signing.getValueType() == JsonValue.ValueType.OBJECT) {
            for (final JsonValue key : RegistryClient.array(signing.asJsonObject(), "gpg_public_keys")) {
                final Optional<String> id = RegistryClient.text(key, "key_id");
                final Optional<String> armor = RegistryClient.text(key, "ascii_armor");
                if (id.isPresent() && armor.isPresent()) {
                    res.add(new SigningKey(id.get(), armor.get()));
                }
            }
        }
        return res;
    }

    /**
     * Array field, empty when absent or of another type.
     * @param obj Object
     * @param field Field
     * @return Array
     */
    private static JsonArray array(final JsonObject obj, final String field) {
        final JsonValue val = obj.getOrDefault(field, JsonValue.NULL);
        return val.getValueType() == JsonValue.ValueType.ARRAY
            ? val.asJsonArray() : JsonValue.EMPTY_JSON_ARRAY;
    }

    /**
     * String field of an object value.
     * @param val Value, ignored unless an object
     * @param field Field
     * @return String when present
     */
    private static Optional<String> text(final JsonValue val, final String field) {
        Optional<String> res = Optional.empty();
        if (val != null && val.getValueType() == JsonValue.ValueType.OBJECT
            && val.asJsonObject().get(field) instanceof JsonString str) {
            res = Optional.of(str.getString());
        }
        return res;
    }

    /**
     * Strings of an array value.
     * @param val Value
     * @return Strings
     */
    private static List<String> strings(final JsonValue val) {
        final List<String> res = new ArrayList<>(0);
        if (val != null && val.getValueType() == JsonValue.ValueType.ARRAY) {
            for (final JsonValue item : val.asJsonArray()) {
                if (item instanceof JsonString str) {
                    res.add(str.getString());
                }
            }
        }
        return res;
    }

    /**
     * Parse a timestamp.
     * @param text Text
     * @return Instant, empty when malformed
     */
    private static Optional<Instant> instant(final String text) {
        Optional<Instant> res;
        try {
            res = Optional.of(OffsetDateTime.parse(text).toInstant());
        } catch (final DateTimeParseException ex) {
            res = Optional.empty();
        }
        return res;
    }

    /**
     * Whether a text is a bare file name.
     * @param val Text
     * @return True for a name without separators, dot segments or NUL
     */
    private static boolean bareName(final String val) {
        return !val.isEmpty() && val.length() <= 255 && !val.contains("/")
            && !val.contains("\\") && !val.contains("..") && val.indexOf('\0') < 0;
    }

    /**
     * Lower case, for cache keys.
     * @param val Text
     * @return Lower case
     */
    private static String lower(final String val) {
        return val.toLowerCase(Locale.ROOT);
    }

    /**
     * Validate a namespace, type, name or provider.
     * @param val Segment
     * @throws IllegalArgumentException When it is not valid
     */
    static void name(final String val) {
        RegistryClient.check(RegistryClient.NAME, val, "name");
    }

    /**
     * Validate a version.
     * @param val Segment
     * @throws IllegalArgumentException When it is not valid
     */
    static void version(final String val) {
        RegistryClient.check(RegistryClient.VERSION, val, "version");
        if (val.contains("..")) {
            throw new IllegalArgumentException("Invalid version");
        }
    }

    /**
     * Validate an operating system or architecture.
     * @param val Segment
     * @throws IllegalArgumentException When it is not valid
     */
    static void platform(final String val) {
        RegistryClient.check(RegistryClient.PLATFORM, val, "platform");
    }

    /**
     * Validate against a pattern.
     * @param pattern Pattern
     * @param val Segment
     * @param what What it is, for the message
     */
    private static void check(final Pattern pattern, final String val, final String what) {
        if (val == null || !pattern.matcher(val).matches()) {
            throw new IllegalArgumentException(String.format("Invalid %s segment", what));
        }
    }
}
