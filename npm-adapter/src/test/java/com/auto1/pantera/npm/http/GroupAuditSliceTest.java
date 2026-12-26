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
package com.auto1.pantera.npm.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.npm.http.audit.GroupAuditSlice;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Test;

/**
 * {@link GroupAuditSlice} when members refuse the caller. A member that refuses
 * (401, 403) or finds the body too large (413) is left out of the merged report
 * with a {@code WARN} naming the group and the member. Only the proxy members have
 * advisories, so they decide: when no proxy member answers and one refuses, the
 * group relays the refusal, when every proxy member finds the body too large, the
 * group answers 413, and when every proxy member fails otherwise, 502, instead of
 * reporting a clean audit; a hosted member's empty answer changes none of these. A
 * group without proxy members decides the same way by all of its members.
 *
 * @since 2.2.21
 */
final class GroupAuditSliceTest {

    /**
     * Group name.
     */
    private static final String GROUP = "npm-group";

    /**
     * Advisories one member reports.
     */
    private static final String ADVISORIES =
        "{\"lodash\":[{\"id\":1,\"severity\":\"high\",\"vulnerable_versions\":\"<4.17.21\"}]}";

    /**
     * Credentials of the caller, which no log may carry.
     */
    private static final String SECRET = "audit-secret-password";

    /**
     * The answer of an audit body over the cap.
     */
    private static final String TOO_LARGE = "{\"error\":\"audit request body is too large\"}";

    /**
     * The answer of a group audit that no member could run.
     */
    private static final String NO_MEMBER =
        "{\"error\":\"no member of the group could run the audit\"}";

    @Test
    void refusingMemberIsLeftOutAndLoggedAtWarn() {
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.npm")) {
            final Response response = GroupAuditSliceTest.audit(
                List.of("npm-local", "npm-proxy"),
                List.of(
                    GroupAuditSliceTest.member(200, GroupAuditSliceTest.ADVISORIES),
                    GroupAuditSliceTest.member(403, "")
                )
            );
            MatcherAssert.assertThat(
                "the members that answered are reported",
                response.status().code(), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "with their advisories",
                response.body().asString(), new IsEqual<>(GroupAuditSliceTest.ADVISORIES)
            );
            final List<Map<String, Object>> refused = GroupAuditSliceTest.refusals(logs);
            MatcherAssert.assertThat(
                "one WARN for the member that refused", refused.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "it names the group",
                refused.get(0).get("repository.name"), new IsEqual<>(GroupAuditSliceTest.GROUP)
            );
            MatcherAssert.assertThat(
                "it names the member",
                refused.get(0).get("member.name"), new IsEqual<>("npm-proxy")
            );
            MatcherAssert.assertThat(
                "it carries the member's status",
                refused.get(0).get("http.response.status_code"), new IsEqual<>(403)
            );
            MatcherAssert.assertThat(
                "no log line of the audit carries the credentials, in any field",
                logs.all().stream()
                    .flatMap(line -> line.values().stream())
                    .anyMatch(value -> String.valueOf(value).contains(GroupAuditSliceTest.SECRET)),
                new IsEqual<>(false)
            );
        }
    }

    @Test
    void refusalRelayedToTheCallerCarriesNoCredentials() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-proxy"),
            List.of(
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.forbidden()
                        .header("X-Echo", headers.values("Authorization").toString())
                        .textBody(headers.values("Authorization").toString())
                        .build()
                )
            )
        );
        MatcherAssert.assertThat(
            "the member's refusal is relayed", response.status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "with no body", response.body().asString(), new IsEqual<>("")
        );
        MatcherAssert.assertThat(
            "and no header of the member's answer",
            response.headers().values("X-Echo"), new IsEqual<>(List.of())
        );
    }

    @Test
    void hostedMemberAnsweringDoesNotHideTheRefusalOfTheProxy() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy"),
            List.of(GroupAuditSliceTest.member(200, "{}"), GroupAuditSliceTest.member(403, "")),
            Set.of("npm-proxy")
        );
        MatcherAssert.assertThat(
            "a hosted member has no advisories: the proxy's refusal is relayed",
            response.status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "with no body", response.body().asString(), new IsEqual<>("")
        );
    }

    @Test
    void hostedMemberAnsweringDoesNotHideTheUnauthorizedProxy() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy"),
            List.of(
                GroupAuditSliceTest.member(200, "{}"),
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.unauthorized()
                        .header("WWW-Authenticate", "Basic realm=\"pantera\"")
                        .build()
                )
            ),
            Set.of("npm-proxy")
        );
        MatcherAssert.assertThat(
            "the proxy's 401 is relayed", response.status().code(), new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "with its challenge",
            response.headers().values("WWW-Authenticate"),
            new IsEqual<>(List.of("Basic realm=\"pantera\""))
        );
    }

    @Test
    void everyProxyMemberFindingTheBodyTooLargeIsRelayedAs413() {
        final String error = "{\"error\":\"audit request body is too large\"}";
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy", "npm-proxy-2"),
            List.of(
                GroupAuditSliceTest.member(200, "{}"),
                GroupAuditSliceTest.member(413, error),
                GroupAuditSliceTest.member(413, error)
            ),
            Set.of("npm-proxy", "npm-proxy-2")
        );
        MatcherAssert.assertThat(
            "no proxy member read the body: 413, not an empty report",
            response.status().code(), new IsEqual<>(413)
        );
        MatcherAssert.assertThat(
            "with the members' reason", response.body().asString(), new IsEqual<>(error)
        );
    }

    @Test
    void oneProxyMemberAnsweringIsReportedWhenAnotherFindsTheBodyTooLarge() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy", "npm-proxy-2"),
            List.of(
                GroupAuditSliceTest.member(200, "{}"),
                GroupAuditSliceTest.member(413, ""),
                GroupAuditSliceTest.member(200, GroupAuditSliceTest.ADVISORIES)
            ),
            Set.of("npm-proxy", "npm-proxy-2")
        );
        MatcherAssert.assertThat(
            "the proxy that answered is reported", response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with its advisories",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.ADVISORIES)
        );
    }

    @Test
    void groupWithoutProxyMembersReportsItsHostedMembers() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-local-2"),
            List.of(GroupAuditSliceTest.member(200, "{}"), GroupAuditSliceTest.member(403, "")),
            Set.of()
        );
        MatcherAssert.assertThat(
            "no proxy member: the hosted members' answer, as before",
            response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "an empty report", response.body().asString(), new IsEqual<>("{}")
        );
    }

    @Test
    void everyMemberRefusingIsRelayedAs403() {
        MatcherAssert.assertThat(
            GroupAuditSliceTest.audit(
                List.of("npm-proxy", "npm-proxy-2"),
                List.of(GroupAuditSliceTest.member(403, ""), GroupAuditSliceTest.member(403, ""))
            ).status().code(),
            new IsEqual<>(403)
        );
    }

    @Test
    void anyMemberUnauthorizedIsRelayedAs401WithItsChallenge() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-proxy", "npm-proxy-2"),
            List.of(
                GroupAuditSliceTest.member(403, ""),
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.unauthorized()
                        .header("WWW-Authenticate", "Basic realm=\"pantera\"")
                        .build()
                )
            )
        );
        MatcherAssert.assertThat(
            "a 401 of any member wins over a 403",
            response.status().code(), new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the client is told how to authenticate",
            response.headers().values("WWW-Authenticate"),
            new IsEqual<>(List.of("Basic realm=\"pantera\""))
        );
    }

    @Test
    void refusalIsRelayedWhenTheOtherMembersFailed() {
        MatcherAssert.assertThat(
            GroupAuditSliceTest.audit(
                List.of("npm-proxy", "npm-proxy-2", "npm-proxy-3"),
                List.of(
                    GroupAuditSliceTest.member(403, ""),
                    GroupAuditSliceTest.member(502, ""),
                    (line, headers, body) -> CompletableFuture.failedFuture(
                        new IllegalStateException("upstream down")
                    )
                )
            ).status().code(),
            new IsEqual<>(403)
        );
    }

    @Test
    void memberFindingTheBodyTooLargeIsLeftOutAndLoggedAtWarn() {
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.npm")) {
            final Response response = GroupAuditSliceTest.audit(
                List.of("npm-proxy", "npm-proxy-2"),
                List.of(
                    GroupAuditSliceTest.member(413, ""),
                    GroupAuditSliceTest.member(200, GroupAuditSliceTest.ADVISORIES)
                )
            );
            MatcherAssert.assertThat(
                "the member that answered is reported",
                response.body().asString(), new IsEqual<>(GroupAuditSliceTest.ADVISORIES)
            );
            final List<Map<String, Object>> refused = GroupAuditSliceTest.refusals(logs);
            MatcherAssert.assertThat(
                "one WARN for the member that refused the body", refused.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "it names the member",
                refused.get(0).get("member.name"), new IsEqual<>("npm-proxy")
            );
            MatcherAssert.assertThat(
                "it carries the member's status",
                refused.get(0).get("http.response.status_code"), new IsEqual<>(413)
            );
        }
    }

    @Test
    void failingMembersAreAnswered502() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-proxy", "npm-proxy-2"),
            List.of(
                GroupAuditSliceTest.member(502, ""),
                (line, headers, body) -> CompletableFuture.failedFuture(
                    new IllegalStateException("upstream down")
                )
            )
        );
        MatcherAssert.assertThat(
            "no member could run the audit: 502, not an empty report that reads as clean",
            response.status().code(), new IsEqual<>(502)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.NO_MEMBER)
        );
    }

    @Test
    void hostedMemberAnsweringDoesNotHideTheFailureOfTheProxies() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy"),
            List.of(GroupAuditSliceTest.member(200, "{}"), GroupAuditSliceTest.member(503, "")),
            Set.of("npm-proxy")
        );
        MatcherAssert.assertThat(
            "a hosted member has no advisories: the failure of the proxy decides",
            response.status().code(), new IsEqual<>(502)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.NO_MEMBER)
        );
    }

    @Test
    void proxyMembersFailingInDifferentWaysAreAnswered502() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-proxy", "npm-proxy-2"),
            List.of(
                GroupAuditSliceTest.member(200, "{}"),
                GroupAuditSliceTest.member(413, GroupAuditSliceTest.TOO_LARGE),
                GroupAuditSliceTest.member(500, "")
            ),
            Set.of("npm-proxy", "npm-proxy-2")
        );
        MatcherAssert.assertThat(
            "not every proxy member found the body too large: 502",
            response.status().code(), new IsEqual<>(502)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.NO_MEMBER)
        );
    }

    @Test
    void everyMemberOfAGroupWithoutProxyMembersFindingTheBodyTooLargeIsRelayedAs413() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-local-2"),
            List.of(
                GroupAuditSliceTest.member(413, GroupAuditSliceTest.TOO_LARGE),
                GroupAuditSliceTest.member(413, GroupAuditSliceTest.TOO_LARGE)
            ),
            Set.of()
        );
        MatcherAssert.assertThat(
            "no member read the body: 413, not an empty report",
            response.status().code(), new IsEqual<>(413)
        );
        MatcherAssert.assertThat(
            "with the members' reason",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.TOO_LARGE)
        );
    }

    @Test
    void everyMemberOfAGroupWithoutProxyMembersFailingIsAnswered502() {
        final Response response = GroupAuditSliceTest.audit(
            List.of("npm-local", "npm-local-2"),
            List.of(GroupAuditSliceTest.member(500, ""), GroupAuditSliceTest.member(413, "")),
            Set.of()
        );
        MatcherAssert.assertThat(
            "no member answered and not every one found the body too large",
            response.status().code(), new IsEqual<>(502)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(GroupAuditSliceTest.NO_MEMBER)
        );
    }

    @Test
    void refusalIsRelayedWhenTheOtherMemberAnswered404() {
        MatcherAssert.assertThat(
            "a 404 member and a 403 member: the refusal is relayed",
            GroupAuditSliceTest.audit(
                List.of("npm-proxy", "npm-proxy-2"),
                List.of(GroupAuditSliceTest.member(404, ""), GroupAuditSliceTest.member(403, ""))
            ).status().code(),
            new IsEqual<>(403)
        );
    }

    @Test
    void groupThatNoMemberCouldAuditNotesWhy() {
        final Map<String, List<Slice>> cases = Map.of(
            "audit_members_failed",
            List.of(GroupAuditSliceTest.member(200, "{}"), GroupAuditSliceTest.member(502, "")),
            "audit_body_too_large",
            List.of(GroupAuditSliceTest.member(200, "{}"), GroupAuditSliceTest.member(413, ""))
        );
        for (final Map.Entry<String, List<Slice>> entry : cases.entrySet()) {
            final String slot = RequestReasons.instance().open();
            GroupAuditSliceTest.audit(
                List.of("npm-local", "npm-proxy"), entry.getValue(), Set.of("npm-proxy"),
                Headers.from(RequestReasons.SLOT_HEADER, slot)
            ).body().asString();
            MatcherAssert.assertThat(
                String.format("the access record says %s", entry.getKey()),
                RequestReasons.instance().close(slot), new IsEqual<>(Optional.of(entry.getKey()))
            );
        }
    }

    @Test
    void groupThatNoMemberCouldAuditLogsEachOutcomeAtWarn() {
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.npm")) {
            GroupAuditSliceTest.audit(
                List.of("npm-local", "npm-proxy", "npm-proxy-2"),
                List.of(
                    GroupAuditSliceTest.member(200, "{}"),
                    GroupAuditSliceTest.member(502, ""),
                    (line, headers, body) -> CompletableFuture.failedFuture(
                        new IllegalStateException("upstream down")
                    )
                ),
                Set.of("npm-proxy", "npm-proxy-2")
            ).body().asString();
            final List<Map<String, Object>> warns = logs.action("group_audit").stream()
                .filter(line -> "WARN".equals(line.get("log.level")))
                .filter(line -> Integer.valueOf(502).equals(line.get("http.response.status_code")))
                .toList();
            MatcherAssert.assertThat(
                "one WARN for the audit no member could run", warns.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "it names each member with its outcome",
                String.valueOf(warns.get(0).get("message")),
                new StringContains(
                    "npm-local: 200, npm-proxy: 502, npm-proxy-2: no answer"
                )
            );
            MatcherAssert.assertThat(
                "it names the group",
                warns.get(0).get("repository.name"), new IsEqual<>(GroupAuditSliceTest.GROUP)
            );
            MatcherAssert.assertThat(
                "it carries the reason",
                warns.get(0).get("event.reason"), new IsEqual<>("audit_members_failed")
            );
        }
    }

    /**
     * Audit through a group whose members are all proxies, with credentials.
     * @param names Member names
     * @param members Member slices
     * @return Response
     */
    private static Response audit(final List<String> names, final List<Slice> members) {
        return GroupAuditSliceTest.audit(names, members, Set.copyOf(names));
    }

    /**
     * Audit through a group of the given members, with credentials.
     * @param names Member names
     * @param members Member slices
     * @param proxies Names of the proxy members
     * @return Response
     */
    private static Response audit(
        final List<String> names, final List<Slice> members, final Set<String> proxies
    ) {
        return GroupAuditSliceTest.audit(names, members, proxies, Headers.EMPTY);
    }

    /**
     * Audit through a group of the given members, with credentials and more headers.
     * @param names Member names
     * @param members Member slices
     * @param proxies Names of the proxy members
     * @param extra Further request headers
     * @return Response
     */
    private static Response audit(
        final List<String> names, final List<Slice> members, final Set<String> proxies,
        final Headers extra
    ) {
        return new GroupAuditSlice(GroupAuditSliceTest.GROUP, names, members, proxies).response(
            new RequestLine(RqMethod.POST, "/-/npm/v1/security/advisories/bulk"),
            Headers.from(new Authorization.Basic("carol", GroupAuditSliceTest.SECRET))
                .addAll(extra),
            new Content.From("{\"lodash\":[\"4.17.20\"]}".getBytes(StandardCharsets.UTF_8))
        ).join();
    }

    /**
     * WARN lines about members that refused the audit.
     * @param logs Captured logs
     * @return Lines
     */
    private static List<Map<String, Object>> refusals(final LogCapture logs) {
        return logs.action("group_audit_member_refused").stream()
            .filter(line -> "WARN".equals(line.get("log.level")))
            .toList();
    }

    /**
     * A member answering a status and a body.
     * @param status Status
     * @param body Body
     * @return Slice
     */
    private static Slice member(final int status, final String body) {
        return (line, headers, content) -> content.asBytesFuture().thenApply(
            ignored -> ResponseBuilder.from(RsStatus.byCode(status)).textBody(body).build()
        );
    }
}
