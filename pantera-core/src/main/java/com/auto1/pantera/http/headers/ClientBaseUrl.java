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
package com.auto1.pantera.http.headers;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.log.EcsLogger;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Optional;

/**
 * Client-facing base URL of the repository a request actually addressed.
 *
 * <p>Stamped once by {@code SliceByPath} as {@link #HEADER} and read by every
 * slice that writes an absolute URL into a response body (npm tarball links).
 * Stamping happens above the group resolver, so a group member sees the
 * <em>group's</em> base rather than its own — which is the whole point: a
 * client that configured the group as its registry must receive URLs under
 * the group, or strict clients (corepack) reject them.</p>
 *
 * <p><b>Forwarded headers are a trust boundary.</b> {@code X-Forwarded-Proto},
 * {@code X-Forwarded-Host}, and {@code X-Forwarded-Prefix} are client-supplied
 * unless something in front of Pantera overwrites them on every inbound
 * request. Honouring them unconditionally lets a client steer the tarball
 * URLs Pantera emits at an arbitrary host, and those responses are
 * cacheable. They are therefore only honoured when the operator has enabled
 * it via the DB-backed {@code trust_forwarded_headers} admin setting
 * (env fallback {@code PANTERA_TRUST_FORWARDED_HEADERS}, default {@code
 * false}); see {@link #ClientBaseUrl(Headers)}.</p>
 *
 * <p><b>{@code Host} is also client-supplied.</b> Even with forwarded
 * headers untrusted, the base is still derived from the raw {@code Host}
 * header by default — a request can carry any {@code Host} it likes. The
 * DB-backed {@code client_base_host_allowlist} admin setting (env fallback
 * {@code PANTERA_CLIENT_BASE_HOST_ALLOWLIST}) restricts which {@code Host}
 * values may be used for derivation; a non-matching {@code Host} is treated
 * exactly as an absent one rather than emitted verbatim. An empty/unset
 * allowlist is permissive (today's behaviour, honouring any {@code Host}).</p>
 *
 * <p><b>On the main port, the canonical base URL setting supersedes both
 * of the above.</b> When the DB-backed {@code client_base_url} admin setting
 * (env fallback {@code PANTERA_CLIENT_BASE_URL}) is non-empty, {@link
 * #absolute(String)} and {@link #derive(String, String)} take the origin
 * (and optional path prefix) from it for every repository with no explicit
 * {@code url:} -- {@code Host} and {@code X-Forwarded-*} are not consulted
 * for them, so a spoofed {@code Host} cannot steer their links. A
 * repository on its own port is not covered: the canonical base names the
 * main port, which does not serve it, so its links come from {@link
 * #served(String)}, the origin the request was served on, under the host
 * allowlist, the forwarded-header trust and the scheme setting. An empty
 * allowlist leaves those links to any {@code Host} a client sends, whatever
 * the canonical base says. The repository-relative
 * path portion is still derived from the request in {@link #derive(String,
 * String)}, since a deployment may use a global path prefix and/or the
 * {@code /api/<type>/<name>} route style. Unset (the default) falls through
 * to tier 3 (request-derived, subject to the allowlist above) exactly as
 * before this setting existed.</p>
 *
 * <p><b>HTTP/3.</b> A request the HTTP/3 listener received carries
 * {@link #TRANSPORT}. It always came over TLS, straight from the client:
 * nothing in front of a QUIC listener rewrites forwarded headers. Its scheme
 * is therefore {@code https}, and {@code X-Forwarded-*} are never read for
 * it, whatever {@code trust_forwarded_headers} says. A forced {@code
 * client_base_scheme} and, on the main port, the canonical base URL still
 * win, as they do on HTTP/1.1 and HTTP/2.</p>
 *
 * <p>All three settings are read dynamically on every construction via {@link
 * ClientBaseUrlSettingsRegistry#active()} — a change made through the admin
 * API applies to the very next request, no restart required. The
 * two-argument constructor bypasses that lookup entirely, for tests that
 * need a fixed, deployment-independent {@code trustForwarded} value.</p>
 */
public final class ClientBaseUrl {

    /**
     * Internal header carrying the addressed repository's client-facing base URL.
     */
    public static final String HEADER = "X-Pantera-Client-Base";

    /**
     * Host emitted when none can be determined — never reachable by a client.
     */
    private static final String FALLBACK_HOST = "localhost";

    /**
     * Scheme emitted when none can be determined.
     */
    private static final String FALLBACK_SCHEME = "http";

    /**
     * Degradation reasons already warned about, so a standing
     * misconfiguration logs once rather than once per request.
     */
    private static final java.util.Set<String> WARNED =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Header stamped by {@code ApiRoutingSlice} with the pre-rewrite client
     * path; preferred over the live request path because it still carries the
     * {@code /api/<type>} segment the client configured as its registry.
     */
    public static final String ORIGINAL_PATH = "X-Original-Path";

    /**
     * Internal header naming the transport a listener received the request
     * over. Only the HTTP/3 listener stamps it, with {@link #HTTP3}; the
     * client-facing entry ({@code EcsLoggingSlice}) drops a client-sent copy
     * on every listener.
     */
    public static final String TRANSPORT = "X-Pantera-Ctx-Transport";

    /**
     * {@link #TRANSPORT} value of a request received over HTTP/3.
     */
    public static final String HTTP3 = "h3";

    /**
     * Request headers.
     */
    private final Headers headers;

    /**
     * Whether {@code X-Forwarded-*} headers are honoured for this instance:
     * never for a request received over HTTP/3.
     */
    private final boolean trustForwarded;

    /**
     * Whether the request was received over HTTP/3, and so over TLS.
     */
    private final boolean http3;

    /**
     * {@code Host} values permitted to be used when deriving a base for this
     * instance. Empty means permissive (any {@code Host} is honoured).
     */
    private final List<String> hostAllowlist;

    /**
     * Scheme + authority of the canonical base URL setting (e.g. {@code
     * https://reg.example.com}), or empty when unset — in which case tier 3
     * (request-derived) is used instead. See {@link #absolute(String)}.
     */
    private final String canonicalOrigin;

    /**
     * Path prefix of the canonical base URL setting (e.g. {@code
     * /artifactory}), or empty when unset or the setting is a bare origin.
     */
    private final String canonicalPrefix;

    /**
     * Client-facing scheme: {@code auto} (derive from the request), or a
     * forced {@code http} / {@code https}.
     */
    private final String schemeSetting;

    /**
     * Ctor. Reads the CURRENT {@code trustForwardedHeaders}, {@code
     * hostAllowlist}, and {@code canonicalBaseUrl} settings from {@link
     * ClientBaseUrlSettingsRegistry} — dynamically, on every call, so a
     * runtime admin-API change is honoured on the next request without
     * restarting the process.
     * @param headers Request headers
     */
    public ClientBaseUrl(final Headers headers) {
        this(headers, ClientBaseUrlSettingsRegistry.active());
    }

    /**
     * Ctor delegating to the field-initializing constructor with the given
     * settings snapshot.
     * @param headers Request headers
     * @param settings Settings snapshot to derive from
     */
    private ClientBaseUrl(final Headers headers, final ClientBaseUrlSettings settings) {
        this(
            headers, settings.trustForwardedHeaders(), settings.hostAllowlist(),
            settings.canonicalBaseUrl(), settings.clientBaseScheme()
        );
    }

    /**
     * Ctor for callers that need a fixed, deployment-independent trust
     * decision (tests). The host allowlist is always empty (permissive) and
     * the canonical base URL is always unset for this constructor — it
     * never consults {@link ClientBaseUrlSettingsRegistry}.
     * @param headers Request headers
     * @param trustForwarded Whether to honour {@code X-Forwarded-Proto},
     *  {@code X-Forwarded-Host}, and {@code X-Forwarded-Prefix}
     */
    public ClientBaseUrl(final Headers headers, final boolean trustForwarded) {
        this(
            headers, trustForwarded, List.of(), "",
            ClientBaseUrlSettings.SCHEME_AUTO
        );
    }

    /**
     * The single field-initializing constructor; every other constructor
     * delegates here via {@code this(...)}.
     * @param headers Request headers
     * @param trustForwarded Whether to honour {@code X-Forwarded-Proto},
     *  {@code X-Forwarded-Host}, and {@code X-Forwarded-Prefix}
     * @param hostAllowlist {@code Host} values permitted for derivation;
     *  empty is permissive
     * @param canonicalBaseUrl Canonical base URL setting (already validated
     *  and normalized by {@link ClientBaseUrlSettings}), or blank when unset
     */
    private ClientBaseUrl(
        final Headers headers, final boolean trustForwarded, final List<String> hostAllowlist,
        final String canonicalBaseUrl, final String schemeSetting
    ) {
        this.headers = headers;
        this.http3 = ClientBaseUrl.HTTP3.equals(
            ClientBaseUrl.firstOf(headers, ClientBaseUrl.TRANSPORT).orElse("")
        );
        this.trustForwarded = trustForwarded && !this.http3;
        this.hostAllowlist = hostAllowlist;
        this.canonicalOrigin = ClientBaseUrl.originOf(canonicalBaseUrl);
        this.canonicalPrefix = ClientBaseUrl.pathOf(canonicalBaseUrl);
        this.schemeSetting = schemeSetting;
    }

    /**
     * Scheme and authority the client used. Honours reverse-proxy forwarding
     * headers only when this instance trusts them; otherwise derives from
     * the {@code Host} header alone (subject to the host allowlist), scheme
     * {@code http}.
     * @return e.g. {@code https://reg.example.com}
     */
    public String origin() {
        final Optional<String> host;
        if (this.trustForwarded) {
            host = this.first("X-Forwarded-Host").or(this::allowedHost);
        } else {
            host = this.allowedHost();
        }
        if (host.isEmpty()) {
            // Emitting a literal localhost produces a URL no client can
            // reach. It is always a misconfiguration (or an HTTP/2 request
            // whose authority never became a Host header), and it used to be
            // entirely silent — which is how it reached production.
            ClientBaseUrl.warnOnce(
                "host_fallback",
                String.format(
                    "No usable Host for client-facing URLs; emitting '%s'. Set the canonical"
                        + " base URL, or add the client-facing hostname to the host allowlist.",
                    ClientBaseUrl.FALLBACK_HOST
                )
            );
        }
        return String.format(
            "%s://%s", this.scheme(), host.orElse(ClientBaseUrl.FALLBACK_HOST)
        );
    }

    /**
     * Client-facing scheme. The {@code client_base_scheme} setting wins when
     * it forces a value; a request received over HTTP/3 is {@code https};
     * otherwise {@code X-Forwarded-Proto} is honoured when trusted, and
     * failing that the scheme is {@code http}.
     *
     * <p>A deployment behind a TLS-terminating layer-4 load balancer (an AWS
     * NLB with a TLS listener, say) receives neither TLS nor {@code
     * X-Forwarded-Proto}: there is no signal to derive from, and the setting
     * is the only way to advertise {@code https}.</p>
     *
     * @return {@code http} or {@code https}
     */
    private String scheme() {
        final String result;
        if (!ClientBaseUrlSettings.SCHEME_AUTO.equals(this.schemeSetting)) {
            result = this.schemeSetting;
        } else if (this.http3) {
            result = "https";
        } else if (this.trustForwarded) {
            final Optional<String> forwarded = this.first("X-Forwarded-Proto");
            if (forwarded.isEmpty()) {
                ClientBaseUrl.warnOnce(
                    "scheme_fallback",
                    "No X-Forwarded-Proto; client-facing URLs will say http. Set"
                        + " client_base_scheme=https if clients reach Pantera over TLS."
                );
            }
            result = forwarded.orElse(ClientBaseUrl.FALLBACK_SCHEME);
        } else {
            result = ClientBaseUrl.FALLBACK_SCHEME;
        }
        return result;
    }

    /**
     * Warn once per distinct reason, so a permanent misconfiguration does not
     * emit a line per request. The set is bounded because its keys are a
     * fixed, small vocabulary.
     *
     * @param reason Stable key identifying the degradation
     * @param message Operator-facing explanation
     */
    private static void warnOnce(final String reason, final String message) {
        if (ClientBaseUrl.WARNED.add(reason)) {
            EcsLogger.warn("com.auto1.pantera.http")
                .message(message)
                .eventCategory("configuration")
                .eventAction("client_base_url_derive")
                .eventOutcome("failure")
                .field("event.reason", reason)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * The {@code Host} header value, but only when it passes the configured
     * host allowlist. {@code Host} is client-supplied; an empty/unset
     * allowlist is permissive (any {@code Host} is honoured, matching the
     * behaviour before this allowlist existed). A non-empty allowlist that
     * the header's value does not match (case-insensitive, exact string
     * including any port) yields empty here — every caller of this method
     * already treats an empty result exactly like an absent {@code Host}
     * header, so a disallowed value is never emitted, only ever silently
     * falls back.
     * @return {@code Host} header value if present and allowed, else empty
     */
    private Optional<String> allowedHost() {
        final Optional<String> host = this.first("Host");
        final Optional<String> result;
        if (host.isEmpty() || this.hostAllowlist.isEmpty()) {
            result = host;
        } else {
            final String candidate = host.get();
            result = this.hostAllowlist.stream().anyMatch(candidate::equalsIgnoreCase)
                ? host : Optional.empty();
        }
        return result;
    }

    /**
     * The already-stamped base, if an outer slice set one.
     * @return Stamped base URL
     */
    public Optional<String> stamped() {
        return this.first(ClientBaseUrl.HEADER);
    }

    /**
     * {@code Vary} response header value for any response whose body embeds
     * a base URL this instance could derive.
     *
     * <p>When the canonical base URL setting is in effect ({@link
     * #canonicalOrigin} non-empty), {@code Host} and {@code X-Forwarded-*}
     * are not consulted at all — see {@link #absolute(String)} — so NEITHER
     * participates here either; an empty string is returned. Getting this
     * backwards (leaving a header in {@code Vary} that no longer influences
     * the body, or — the dangerous direction — dropping one that still
     * does) is exactly the kind of stale {@code Vary} that lets a shared
     * cache cross-serve a response built for a different request. Otherwise
     * {@code Host} always participates (see {@link #origin()}); the {@code
     * X-Forwarded-*} triplet only participates when this instance trusts
     * forwarded headers, since {@link #origin()} and
     * {@link #forwardedPrefix()} only read them in that case. A body built
     * from {@link #served(String)} (a repository on its own port) varies on
     * {@link #servedVaryHeaderValue()} instead, canonical base or not.</p>
     *
     * <p>Deliberately independent of the headers this instance was built
     * with: whether a header participates in the derivation is a property
     * of the CURRENT settings ({@link #trustForwarded} / {@link
     * #canonicalOrigin}, resolved dynamically at construction via {@link
     * ClientBaseUrlSettingsRegistry#active()} — never a boot-time snapshot),
     * not a per-request one, so callers may compute this from any {@link
     * ClientBaseUrl} instance, including one built from headers unrelated to
     * the response being built. A change applied through the admin API is
     * therefore reflected in the very next response's {@code Vary} header,
     * with no restart. The one exception is the HTTP/3 marker ({@link
     * #TRANSPORT}): forwarded headers never shape a response to an HTTP/3
     * request, so they are not listed for one.</p>
     *
     * @return Vary header value, or {@code ""} when nothing varies
     */
    public String varyHeaderValue() {
        final String result;
        if (this.canonicalOrigin.isEmpty()) {
            result = this.servedVaryHeaderValue();
        } else {
            result = "";
        }
        return result;
    }

    /**
     * {@code Vary} response header value for a response whose body embeds
     * the base {@link #served(String)} derives, which never reads the
     * canonical base URL: {@code Host}, and the {@code X-Forwarded-*}
     * triplet when this instance trusts forwarded headers (never for a
     * request received over HTTP/3).
     *
     * @return Vary header value, never empty
     */
    public String servedVaryHeaderValue() {
        final String result;
        if (this.trustForwarded) {
            result = "Host, X-Forwarded-Proto, X-Forwarded-Host, X-Forwarded-Prefix";
        } else {
            result = "Host";
        }
        return result;
    }

    /**
     * Build the absolute repository base by removing the slice-relative
     * remainder from the client-facing path.
     *
     * <p>Returns empty when {@code remainder} is not a suffix of
     * {@code originalClientPath} — deliberately preferring "no value" over a
     * wrong URL, so consumers fall through to their existing fallback chain.</p>
     *
     * @param originalClientPath Path as the client sent it
     * @param remainder Path relative to the repository, e.g. {@code /pnpm}
     * @return Absolute base URL, or empty if it cannot be derived safely
     */
    public Optional<String> derive(final String originalClientPath, final String remainder) {
        final Optional<String> result;
        if (originalClientPath == null || originalClientPath.isEmpty()) {
            result = Optional.empty();
        } else if (remainder == null || remainder.isEmpty() || "/".equals(remainder)) {
            result = Optional.of(this.absolute(originalClientPath));
        } else if (originalClientPath.endsWith(remainder)) {
            result = Optional.of(
                this.absolute(
                    originalClientPath.substring(
                        0, originalClientPath.length() - remainder.length()
                    )
                )
            );
        } else {
            result = Optional.empty();
        }
        return result;
    }

    /**
     * Prepend a base to a repository path: the canonical base URL setting
     * when one is configured (tier 2 — {@code Host}/{@code X-Forwarded-*}
     * are never consulted in this branch, see {@link #origin()}), otherwise
     * the request-derived origin and any forwarded prefix (tier 3, today's
     * behaviour).
     *
     * <p>Tier 2 avoids doubling the canonical prefix: when the derived
     * {@code repoPath} already starts with it — the deployment's global
     * path prefix happens to equal the canonical setting's own path prefix
     * — only the origin is prepended, since the prefix is already present.</p>
     *
     * @param repoPath Repository base path
     * @return Absolute URL without a trailing slash
     */
    public String absolute(final String repoPath) {
        final String path = ClientBaseUrl.withoutTrailingSlash(repoPath);
        final String result;
        if (this.canonicalOrigin.isEmpty()) {
            result = this.origin() + this.forwardedPrefix() + path;
        } else if (!this.canonicalPrefix.isEmpty() && path.startsWith(this.canonicalPrefix)) {
            result = this.canonicalOrigin + path;
        } else {
            result = this.canonicalOrigin + this.canonicalPrefix + path;
        }
        return result;
    }

    /**
     * Prepend the origin this request was served on to a repository path,
     * whatever the canonical base URL setting says (tier 3 of {@link
     * #absolute(String)}).
     *
     * <p>For a repository served on its own port: the canonical base names
     * the main port's origin, which does not serve that repository, so its
     * links must point at the origin the client reached. The scheme follows
     * {@link #origin()}: a forced {@code client_base_scheme}, {@code https}
     * for a request received over HTTP/3, a trusted {@code
     * X-Forwarded-Proto}, else {@code http}. The authority is the {@code Host}
     * header ({@code :authority} on HTTP/3), subject to the host allowlist,
     * or a trusted {@code X-Forwarded-Host}; a trusted {@code
     * X-Forwarded-Prefix} is kept.</p>
     *
     * @param repoPath Repository base path
     * @return Absolute URL without a trailing slash
     */
    public String served(final String repoPath) {
        return this.origin() + this.forwardedPrefix()
            + ClientBaseUrl.withoutTrailingSlash(repoPath);
    }

    /**
     * Scheme + authority of a canonical base URL setting value, e.g. {@code
     * https://reg.example.com} out of {@code https://reg.example.com/artifactory}.
     * Defensive against a non-parseable value even though every value
     * reaching this method already passed {@link ClientBaseUrlSettings}'s
     * validation.
     * @param canonicalBaseUrl Canonical base URL setting, or blank when unset
     * @return {@code scheme://authority}, or {@code ""} when unset/unparseable
     */
    private static String originOf(final String canonicalBaseUrl) {
        String result = "";
        if (canonicalBaseUrl != null && !canonicalBaseUrl.isBlank()) {
            try {
                final URI uri = new URI(canonicalBaseUrl);
                result = uri.getScheme() + "://" + uri.getAuthority();
            } catch (final URISyntaxException ex) {
                result = "";
            }
        }
        return result;
    }

    /**
     * Path prefix of a canonical base URL setting value, e.g. {@code
     * /artifactory} out of {@code https://reg.example.com/artifactory}, or
     * {@code ""} for a bare origin. Defensive against a non-parseable value
     * for the same reason as {@link #originOf(String)}.
     * @param canonicalBaseUrl Canonical base URL setting, or blank when unset
     * @return Path prefix without a trailing slash, or {@code ""}
     */
    private static String pathOf(final String canonicalBaseUrl) {
        String result = "";
        if (canonicalBaseUrl != null && !canonicalBaseUrl.isBlank()) {
            try {
                final String path = new URI(canonicalBaseUrl).getRawPath();
                if (path != null) {
                    result = path;
                }
            } catch (final URISyntaxException ex) {
                result = "";
            }
        }
        return result;
    }

    /**
     * Reverse-proxy path prefix stripped before forwarding, if declared and
     * this instance trusts forwarded headers; otherwise treated as absent.
     * @return Prefix without a trailing slash, or empty string
     */
    private String forwardedPrefix() {
        final String result;
        if (this.trustForwarded) {
            result = this.first("X-Forwarded-Prefix")
                .map(ClientBaseUrl::withoutTrailingSlash)
                .orElse("");
        } else {
            result = "";
        }
        return result;
    }

    /**
     * First non-blank value of a header, taking the leftmost entry of a
     * comma-separated forwarded chain.
     * @param name Header name
     * @return Header value
     */
    private Optional<String> first(final String name) {
        return ClientBaseUrl.firstOf(this.headers, name);
    }

    /**
     * First non-blank value of a header, taking the leftmost entry of a
     * comma-separated forwarded chain.
     * @param headers Headers
     * @param name Header name
     * @return Header value
     */
    private static Optional<String> firstOf(final Headers headers, final String name) {
        final List<String> values = headers.values(name);
        Optional<String> result = Optional.empty();
        if (!values.isEmpty()) {
            final String raw = values.get(0);
            if (raw != null && !raw.isBlank()) {
                final int comma = raw.indexOf(',');
                final String single;
                if (comma >= 0) {
                    single = raw.substring(0, comma);
                } else {
                    single = raw;
                }
                result = Optional.of(single.trim());
            }
        }
        return result;
    }

    /**
     * Drop a single trailing slash so concatenation never doubles it.
     * @param value Path or prefix
     * @return Value without a trailing slash
     */
    private static String withoutTrailingSlash(final String value) {
        final String result;
        if (value.length() > 1 && value.endsWith("/")) {
            result = value.substring(0, value.length() - 1);
        } else if ("/".equals(value)) {
            result = "";
        } else {
            result = value;
        }
        return result;
    }
}
