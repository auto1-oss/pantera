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
package com.auto1.pantera.npm.http.audit;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import javax.json.JsonObject;
import javax.json.JsonReader;
import javax.json.JsonValue;

/**
 * Group audit slice - aggregates audit results from all member repositories.
 *
 * <p>For npm groups with both local and proxy members, this slice ensures that
 * vulnerability data from upstream registries is preserved when combining
 * results from multiple backends.
 *
 * <p>It queries all members in parallel, waits for their responses, and merges
 * the vulnerability data from all sources.
 *
 * <p>Each member checks the caller's credentials as for a read of it. A member
 * that refuses the caller (401, 403) or the size of the body (413) is left out of
 * the merged report, with a {@code WARN} naming the group and the member. Only a
 * proxy member (or a nested group with one) has advisories: a hosted member always
 * answers an empty report. So when the group has a proxy member, the proxy members
 * decide; a group without one is decided by all of its members. When no member that
 * decides answers, the group relays the refusal of a member that refused the caller
 * (401 when any member answered 401, with its challenge, else 403); failing that, it
 * answers 413 when every member that decides found the body too large, else 502
 * ({@code {"error":"no member of the group could run the audit"}}), with a
 * {@code WARN} naming each member and what it answered, instead of an empty report
 * that would read as clean. Members that fail or do not answer in time are left
 * out of a report.
 *
 * <p><b>Trace context contract.</b> Trace context (trace.id / span.id /
 * span.parent.id) is inherited from the {@code EcsLoggingSlice} MDC scope
 * set at request entry. Any async hop introduced in this slice MUST use
 * {@code ContextualExecutor.contextualize(...)} (or an equivalent MDC
 * capture-and-restore) to preserve trace.id across the executor
 * boundary — without it, log lines emitted from the worker thread
 * surface in Kibana with no trace correlation back to the originating
 * request.
 *
 * @since 1.1
 */
public final class GroupAuditSlice implements Slice {

    /**
     * Timeout for audit queries in seconds.
     */
    private static final long AUDIT_TIMEOUT_SECONDS = 30;

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.npm";

    /**
     * Reason of the access record of a group audit that no member could run.
     */
    static final String FAILED = "audit_members_failed";

    /**
     * Named member with its slice.
     */
    private static final class NamedMember {
        private final String name;
        private final Slice slice;

        NamedMember(final String name, final Slice slice) {
            this.name = name;
            this.slice = slice;
        }
    }

    /**
     * What one member answered.
     */
    private static final class Answer {

        /**
         * No answer: the member failed or did not answer in time.
         */
        static final Answer NONE = new Answer(0, Json.createObjectBuilder().build(), Headers.EMPTY);

        /**
         * Status of the member's answer; 0 when it did not answer.
         */
        private final int status;

        /**
         * Advisories of a successful answer, else empty.
         */
        private final JsonObject advisories;

        /**
         * Headers of the answer.
         */
        private final Headers headers;

        Answer(final int status, final JsonObject advisories, final Headers headers) {
            this.status = status;
            this.advisories = advisories;
            this.headers = headers;
        }

        /**
         * Whether the member answered the audit.
         * @return True for a 2xx answer
         */
        boolean answered() {
            return this.status >= 200 && this.status < 300;
        }

        /**
         * Whether the member found the body too large.
         * @return True for 413
         */
        boolean tooLarge() {
            return this.status == 413;
        }
    }

    /**
     * Group repository name.
     */
    private final String group;

    /**
     * Member repository slices with their names (local + proxy repos).
     */
    private final List<NamedMember> members;

    /**
     * Names of the members that are proxies, or groups with a proxy.
     */
    private final java.util.Set<String> proxies;

    /**
     * Constructor.
     * @param group Group repository name
     * @param memberNames List of member repository names
     * @param memberSlices List of member repository slices (same order as names)
     * @param proxies Names of the members that are proxies or groups with a proxy
     */
    public GroupAuditSlice(
        final String group, final List<String> memberNames, final List<Slice> memberSlices,
        final java.util.Set<String> proxies
    ) {
        this.group = group;
        if (memberNames.size() != memberSlices.size()) {
            throw new IllegalArgumentException(
                "Member names and slices must have same size: " +
                memberNames.size() + " vs " + memberSlices.size()
            );
        }
        this.members = new java.util.ArrayList<>(memberNames.size());
        for (int i = 0; i < memberNames.size(); i++) {
            this.members.add(new NamedMember(memberNames.get(i), memberSlices.get(i)));
        }
        this.proxies = java.util.Set.copyOf(proxies);
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final long startTime = System.currentTimeMillis();

        // Log member names for observability
        final String memberList = this.members.stream()
            .map(m -> m.name)
            .reduce((a, b) -> a + ", " + b)
            .orElse("(none)");

        EcsLogger.info(GroupAuditSlice.LOGGER)
            .message(String.format("NPM Group Audit - START - querying %d members: [%s]", this.members.size(), memberList))
            .eventCategory("web")
            .eventAction("group_audit_start")
            .field("repository.name", this.group)
            .field("url.path", line.uri().getPath())
            .field("log.source", "application")
            .log();

        // Read the body once (it will be reused for all members). The buffer
        // grows with the bytes received: the declared Content-Length is not
        // passed on. AuditBodyCapSlice, in front of this slice, bounds the body.
        return new Content.From(body).asBytesFuture().thenCompose(bodyBytes -> {
            // Query all members in parallel so vulnerabilities from proxy members are included
            final List<CompletableFuture<Answer>> auditResults = new java.util.ArrayList<>();
            for (final NamedMember member : this.members) {
                // Rewrite path to include member prefix.
                // Member slices are wrapped in TrimPathSlice which expects /member-name/path
                final RequestLine rewritten = rewritePath(line, member.name);
                auditResults.add(this.queryMember(member, rewritten, headers, bodyBytes));
            }

            // Wait for ALL members to respond (not just the first success!), at most
            // AUDIT_TIMEOUT_SECONDS: a member that has not answered by then is left out.
            // Use handleAsync to avoid blocking Vert.x event loop thread
            return CompletableFuture.allOf(auditResults.toArray(new CompletableFuture[0]))
                .orTimeout(AUDIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .handleAsync((v, err) -> {
                    if (err != null) {
                        EcsLogger.error(GroupAuditSlice.LOGGER)
                            .message("NPM Group Audit: not every member answered in time")
                            .eventCategory("web")
                            .eventAction("group_audit")
                            .eventOutcome("failure")
                            .duration(System.currentTimeMillis() - startTime)
                            .error(err)
                            .field("repository.name", this.group)
                            .field("log.source", "application")
                            .log();
                    }
                    // This runs on ForkJoinPool.commonPool(), not Vert.x event loop
                    final List<Answer> answers = new java.util.ArrayList<>(auditResults.size());
                    for (final CompletableFuture<Answer> future : auditResults) {
                        // getNow() is non-blocking; a member still pending did not answer
                        answers.add(future.getNow(Answer.NONE));
                    }
                    return this.merged(
                        answers, headers, System.currentTimeMillis() - startTime
                    );
                });
        });
    }

    /**
     * The group's answer from its members' answers (in the order of the members):
     * the merged advisories of the members that answered, when a member that decides
     * answered (a proxy member, or any member of a group without one); else the
     * refusal of a member that refused the caller (401 before 403); else 413 when
     * every member that decides found the body too large; else 502.
     * @param answers Members' answers
     * @param headers Request headers, for the reason of a 413 or 502
     * @param duration Time taken, in milliseconds
     * @return Response
     */
    private Response merged(
        final List<Answer> answers, final Headers headers, final long duration
    ) {
        // Merge all vulnerability results using a Map to deduplicate
        final Map<String, JsonValue> merged = new HashMap<>();
        int emptyCount = 0;
        int nonEmptyCount = 0;
        // Only a proxy member has advisories: when the group has one, a hosted
        // member's empty answer must not make the audit read as clean.
        final boolean byProxies = this.members.stream()
            .anyMatch(member -> this.proxies.contains(member.name));
        boolean decided = false;
        int deciders = 0;
        int tooLarge = 0;
        Answer unauthorized = null;
        Answer forbidden = null;
        for (int idx = 0; idx < answers.size(); idx++) {
            final Answer answer = answers.get(idx);
            if (!byProxies || this.proxies.contains(this.members.get(idx).name)) {
                deciders += 1;
                decided |= answer.answered();
                if (answer.tooLarge()) {
                    tooLarge += 1;
                }
            }
            if (answer.status == 401 && unauthorized == null) {
                unauthorized = answer;
            } else if (answer.status == 403 && forbidden == null) {
                forbidden = answer;
            }
            if (answer.advisories.isEmpty()) {
                emptyCount++;
            } else {
                nonEmptyCount++;
                // Merge entries - later entries with same key overwrite
                answer.advisories.forEach(merged::put);
            }
        }
        if (!decided && (unauthorized != null || forbidden != null)) {
            final Answer refusal;
            if (unauthorized != null) {
                refusal = unauthorized;
            } else {
                refusal = forbidden;
            }
            EcsLogger.warn(GroupAuditSlice.LOGGER)
                .message(
                    String.format(
                        "NPM Group Audit - no %s answered and a member refused the caller:"
                            + " relaying %d",
                        GroupAuditSlice.deciders(byProxies), refusal.status
                    )
                )
                .eventCategory("web")
                .eventAction("group_audit")
                .eventOutcome("failure")
                .duration(duration)
                .field("repository.name", this.group)
                .field("http.response.status_code", refusal.status)
                .field("log.source", "application")
                .log();
            final ResponseBuilder builder = ResponseBuilder.from(RsStatus.byCode(refusal.status));
            if (refusal.status == 401) {
                for (final String challenge : refusal.headers.values("WWW-Authenticate")) {
                    builder.header(new Header("WWW-Authenticate", challenge));
                }
            }
            return builder.build();
        }
        if (!decided) {
            return this.unanswered(
                answers, headers, byProxies, deciders > 0 && deciders == tooLarge, duration
            );
        }
        if (merged.isEmpty()) {
            EcsLogger.info(GroupAuditSlice.LOGGER)
                .message(String.format("NPM Group Audit - no vulnerabilities found: %d empty, %d non-empty members", emptyCount, nonEmptyCount))
                .eventCategory("web")
                .eventAction("group_audit")
                .eventOutcome("success")
                .duration(duration)
                .field("repository.name", this.group)
                .field("log.source", "application")
                .log();
            return ResponseBuilder.ok()
                .jsonBody(Json.createObjectBuilder().build())
                .build();
        }

        EcsLogger.info(GroupAuditSlice.LOGGER)
            .message(String.format("NPM Group Audit - found %d vulnerabilities: %d empty, %d non-empty members", merged.size(), emptyCount, nonEmptyCount))
            .eventCategory("web")
            .eventAction("group_audit")
            .eventOutcome("success")
            .duration(duration)
            .field("repository.name", this.group)
            .field("log.source", "application")
            .log();

        // Build merged response
        final var builder = Json.createObjectBuilder();
        merged.forEach(builder::add);

        return ResponseBuilder.ok()
            .jsonBody(builder.build())
            .build();
    }

    /**
     * The group's answer when no member that decides answered and none refused the
     * caller: 413 when every member that decides found the body too large, else 502.
     * Either is logged at {@code WARN} with what each member answered.
     * @param answers Members' answers
     * @param headers Request headers, for the reason of the answer
     * @param byProxies Whether the proxy members decide
     * @param tooLarge Whether every member that decides found the body too large
     * @param duration Time taken, in milliseconds
     * @return Response
     */
    private Response unanswered(
        final List<Answer> answers, final Headers headers, final boolean byProxies,
        final boolean tooLarge, final long duration
    ) {
        final StringBuilder outcomes = new StringBuilder();
        for (int idx = 0; idx < answers.size(); idx++) {
            if (idx > 0) {
                outcomes.append(", ");
            }
            outcomes.append(this.members.get(idx).name).append(": ");
            final int status = answers.get(idx).status;
            if (status == 0) {
                outcomes.append("no answer");
            } else {
                outcomes.append(status);
            }
        }
        final String deciders = GroupAuditSlice.deciders(byProxies);
        final int code;
        final String reason;
        final String message;
        final Response response;
        if (tooLarge) {
            code = 413;
            reason = AuditBodyCapSlice.REASON;
            message = String.format(
                "NPM Group Audit - every %s found the body too large (%s): relaying 413",
                deciders, outcomes
            );
            response = ResponseBuilder.payloadTooLarge()
                .jsonBody(AuditBodyCapSlice.tooLargeBody())
                .build();
        } else {
            code = 502;
            reason = GroupAuditSlice.FAILED;
            message = String.format(
                "NPM Group Audit - no %s could run the audit (%s): answering 502",
                deciders, outcomes
            );
            response = ResponseBuilder.badGateway()
                .jsonBody(
                    Json.createObjectBuilder()
                        .add("error", "no member of the group could run the audit")
                        .build()
                )
                .build();
        }
        RequestReasons.instance().note(headers, reason);
        EcsLogger.warn(GroupAuditSlice.LOGGER)
            .message(message)
            .eventCategory("web")
            .eventAction("group_audit")
            .eventOutcome("failure")
            .duration(duration)
            .field("event.reason", reason)
            .field("repository.name", this.group)
            .field("http.response.status_code", code)
            .field("log.source", "application")
            .log();
        return response;
    }

    /**
     * What decides a group's audit, for the log.
     * @param byProxies Whether the proxy members decide
     * @return Description
     */
    private static String deciders(final boolean byProxies) {
        final String res;
        if (byProxies) {
            res = "proxy member";
        } else {
            res = "member";
        }
        return res;
    }

    /**
     * Query a member repository for audit results.
     * @param member Named member with slice
     * @param line Request line (already rewritten with member prefix)
     * @param headers Request headers
     * @param bodyBytes Request body bytes
     * @return Future with the member's answer (never fails - no answer on error)
     */
    private CompletableFuture<Answer> queryMember(
        final NamedMember member,
        final RequestLine line,
        final Headers headers,
        final byte[] bodyBytes
    ) {
        EcsLogger.debug(GroupAuditSlice.LOGGER)
            .message("Querying member for audit: " + member.name)
            .eventCategory("web")
            .eventAction("group_audit")
            .field("url.path", line.uri().getPath())
            .field("log.source", "application")
            .log();

        return member.slice.response(
            line,
            dropFullPathHeader(headers),
            new Content.From(bodyBytes)
        ).thenCompose(response -> {
            final int status = response.status().code();
            // Check status - only parse successful responses
            if (!response.status().success()) {
                if (status == 401 || status == 403 || status == 413) {
                    // The member refused the caller or the body: left out of the
                    // report, which would otherwise read as clean for its packages.
                    EcsLogger.warn(GroupAuditSlice.LOGGER)
                        .message(
                            String.format(
                                "NPM Group Audit - member '%s' of group '%s' refused the audit"
                                    + " (%d): its advisories are left out",
                                member.name, this.group, status
                            )
                        )
                        .eventCategory("web")
                        .eventAction("group_audit_member_refused")
                        .eventOutcome("failure")
                        .field("repository.name", this.group)
                        .field("member.name", member.name)
                        .field("http.response.status_code", status)
                        .field("log.source", "application")
                        .log();
                } else {
                    EcsLogger.debug(GroupAuditSlice.LOGGER)
                        .message("Member audit returned non-success status: " + member.name)
                        .eventCategory("web")
                        .eventAction("group_audit")
                        .field("repository.name", this.group)
                        .field("member.name", member.name)
                        .field("http.response.status_code", status)
                        .field("log.source", "http")
                        .log();
                }
                // Drain body
                return response.body().asBytesFuture().thenApply(
                    ignored -> new Answer(
                        status, Json.createObjectBuilder().build(), response.headers()
                    )
                );
            }
            return response.body().asBytesFuture()
                .thenApply(bytes -> {
                    try {
                        final String json = new String(bytes, StandardCharsets.UTF_8);
                        if (json.isBlank() || "{}".equals(json)) {
                            EcsLogger.debug(GroupAuditSlice.LOGGER)
                                .message("Member returned empty audit response: " + member.name)
                                .eventCategory("web")
                                .eventAction("group_audit")
                                .field("log.source", "application")
                                .log();
                            return new Answer(
                                status, Json.createObjectBuilder().build(), response.headers()
                            );
                        }
                        try (JsonReader reader = Json.createReader(new StringReader(json))) {
                            final JsonObject result = reader.readObject();
                            EcsLogger.debug(GroupAuditSlice.LOGGER)
                                .message(String.format("Member '%s' returned audit data with %d entries", member.name, result.size()))
                                .eventCategory("web")
                                .eventAction("group_audit")
                                .field("log.source", "application")
                                .log();
                            return new Answer(status, result, response.headers());
                        }
                    } catch (Exception e) {
                        EcsLogger.warn(GroupAuditSlice.LOGGER)
                            .message("Failed to parse audit response from member: " + member.name)
                            .eventCategory("web")
                            .eventAction("group_audit")
                            .error(e)
                            .field("log.source", "application")
                            .log();
                        return new Answer(
                            status, Json.createObjectBuilder().build(), response.headers()
                        );
                    }
                });
        }).exceptionally(err -> {
            EcsLogger.warn(GroupAuditSlice.LOGGER)
                .message("Member audit query failed: " + member.name)
                .eventCategory("web")
                .eventAction("group_audit")
                .error(err)
                .field("repository.name", this.group)
                .field("member.name", member.name)
                .field("log.source", "application")
                .log();
            return Answer.NONE;
        });
    }

    /**
     * Rewrite request path to include member repository name.
     *
     * <p>Member slices are wrapped in TrimPathSlice which expects paths with member prefix.
     * Example: /-/npm/v1/security/advisories/bulk → /npm-proxy/-/npm/v1/security/advisories/bulk
     *
     * @param original Original request line
     * @param memberName Member repository name to prefix
     * @return Rewritten request line with member prefix
     */
    private static RequestLine rewritePath(final RequestLine original, final String memberName) {
        final URI uri = original.uri();
        final String raw = uri.getRawPath();
        final String base = raw.startsWith("/") ? raw : "/" + raw;
        final String prefix = "/" + memberName + "/";

        // Avoid double-prefixing
        final String path = base.startsWith(prefix) ? base : ("/" + memberName + base);

        final StringBuilder full = new StringBuilder(path);
        if (uri.getRawQuery() != null) {
            full.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            full.append('#').append(uri.getRawFragment());
        }

        return new RequestLine(
            original.method().value(),
            full.toString(),
            original.version()
        );
    }

    /**
     * Drop X-FullPath header from headers (internal header, not needed for members).
     */
    private static Headers dropFullPathHeader(final Headers headers) {
        return new Headers(
            headers.asList().stream()
                .filter(h -> !"X-FullPath".equalsIgnoreCase(h.getKey()))
                .toList()
        );
    }
}
