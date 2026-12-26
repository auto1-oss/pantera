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
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.security.pgp.ScopedKeyrings;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link TerraformProxySlice}.
 *
 * @since 2.2.21
 */
final class TerraformProxySliceTest {

    @Test
    void unknownPath404() throws Exception {
        final String slot = RequestReasons.instance().open();
        final Response res = TerraformProxySliceTest.slice(
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.ok().build()
            )
        ).response(
            new RequestLine(RqMethod.GET, "/v1/unknown/thing"),
            Headers.from(RequestReasons.SLOT_HEADER, slot),
            Content.EMPTY
        ).get();
        MatcherAssert.assertThat("status", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the reason is noted",
            RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.of("not_found"))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/v1/providers/../x/versions",
        "/v1/providers/%2e%2e/x/versions",
        "/v1/providers/%2E%2E/x/versions",
        "/v1/providers/./x/versions",
        "/releases/../x",
        "/releases/consul/./1.0/f",
        "/releases//consul/1.0/f",
        "/modules/hashicorp/../aws/0.1.0.tar.gz"
    })
    void dotSegmentsAre404(final String path) throws Exception {
        final String slot = RequestReasons.instance().open();
        final Response res = TerraformProxySliceTest.slice(
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.ok().build()
            )
        ).response(
            new RequestLine(RqMethod.GET, path),
            Headers.from(RequestReasons.SLOT_HEADER, slot),
            Content.EMPTY
        ).get();
        MatcherAssert.assertThat(path, res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "reason", RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.of("not_found"))
        );
    }

    @Test
    void unsupportedMethod404() throws Exception {
        MatcherAssert.assertThat(
            "a POST to a known path is not routed",
            TerraformProxySliceTest.slice(
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.ok().build()
                )
            ).response(
                new RequestLine(RqMethod.POST, "/v1/providers/hashicorp/aws/versions"),
                Headers.EMPTY,
                Content.EMPTY
            ).get().status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/v1/providers/hashicorp/aws/versions",
        "/v1/providers/hashicorp/aws/5.1.0/download/linux/amd64",
        "/providers/hashicorp/aws/5.1.0/terraform-provider-aws_5.1.0_linux_amd64.zip",
        "/providers/hashicorp/aws/5.1.0/terraform-provider-aws_5.1.0_SHA256SUMS",
        "/providers/hashicorp/aws/5.1.0/terraform-provider-aws_5.1.0_SHA256SUMS.sig",
        "/v1/modules/hashicorp/consul/aws/versions",
        "/v1/modules/hashicorp/consul/aws/0.1.0/download",
        "/modules/hashicorp/consul/aws/0.1.0.tar.gz",
        "/releases/terraform/1.9.0/terraform_1.9.0_linux_amd64.zip",
        "/releases/terraform/",
        "/releases/terraform/index.json"
    })
    void headAnswersLikeGet(final String path) throws Exception {
        final AtomicInteger gets = new AtomicInteger();
        final TerraformProxySlice slice = TerraformProxySliceTest.slice(
            (line, headers, body) -> {
                if (line.method() == RqMethod.GET) {
                    gets.incrementAndGet();
                }
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok().textBody("payload").build()
                );
            }
        );
        final Response get = slice.response(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, Content.EMPTY
        ).get();
        final Response head = slice.response(
            new RequestLine(RqMethod.HEAD, path), Headers.EMPTY, Content.EMPTY
        ).get();
        MatcherAssert.assertThat("GET is routed", get.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("HEAD is routed", head.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "HEAD asked the handler as GET",
            gets.get(),
            new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "HEAD has no body",
            head.body().asBytesFuture().get().length,
            new IsEqual<>(0)
        );
    }

    @Test
    void releasesRouteServed() throws Exception {
        final FakeHosts hosts = new FakeHosts();
        final Response res = new TerraformProxySlice(
            hosts, URI.create("https://registry.terraform.io"),
            new InMemoryStorage(), "tf", NoopCooldownService.INSTANCE,
            new WatchedKeyring(), new InMemoryShasumPins(),
            TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS, Optional.empty(),
            () -> java.time.Duration.ofDays(7)
        ).response(
            new RequestLine(RqMethod.GET, "/releases/terraform/1.9.0/terraform_1.9.0_SHA256SUMS"),
            Headers.EMPTY,
            Content.EMPTY
        ).get();
        MatcherAssert.assertThat(
            "releases.hashicorp.com has no such release, so neither do we",
            res.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the sums are asked from releases.hashicorp.com, never from the registry",
            hosts.asked().contains(
                "https://releases.hashicorp.com/terraform/1.9.0/terraform_1.9.0_SHA256SUMS"
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "nothing else is asked",
            hosts.asked().stream().allMatch(
                url -> url.startsWith("https://releases.hashicorp.com/terraform/1.9.0/")
            ),
            new IsEqual<>(true)
        );
    }

    @Test
    void clientUsesRepoRemoteAsBase() throws Exception {
        final List<String> hosts = new ArrayList<>(0);
        final ClientSlices clients = new ClientSlices() {
            @Override
            public Slice http(final String host) {
                return this.http(host, -1);
            }

            @Override
            public Slice http(final String host, final int port) {
                return this.record(host);
            }

            @Override
            public Slice https(final String host) {
                return this.record(host);
            }

            @Override
            public Slice https(final String host, final int port) {
                return this.record(host);
            }

            private Slice record(final String host) {
                return (line, headers, body) -> {
                    hosts.add(host + line.uri().getPath());
                    return java.util.concurrent.CompletableFuture.completedFuture(
                        com.auto1.pantera.http.ResponseBuilder.ok()
                            .body("{\"versions\":[]}".getBytes()).build()
                    );
                };
            }
        };
        new TerraformProxySlice(
            clients, URI.create("https://registry.opentofu.org"),
            new InMemoryStorage(), "tofu", NoopCooldownService.INSTANCE,
            ScopedKeyrings.active(), new InMemoryShasumPins(),
            TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS, Optional.empty(),
            () -> java.time.Duration.ofDays(7)
        ).response(
            new RequestLine(RqMethod.GET, "/v1/providers/example/demo/versions"),
            Headers.EMPTY, Content.EMPTY
        ).get();
        MatcherAssert.assertThat(
            "the repository's own remote is asked, not registry.terraform.io",
            hosts,
            new IsEqual<>(List.of("registry.opentofu.org/v1/providers/example/demo/versions"))
        );
    }

    @Test
    void providerDownloadRouteServed() throws Exception {
        final FakeHosts hosts = new FakeHosts();
        final Response res = new TerraformProxySlice(
            hosts, URI.create("https://registry.example.com"),
            new InMemoryStorage(), "tf", NoopCooldownService.INSTANCE,
            new WatchedKeyring(), new InMemoryShasumPins(),
            Set.of("releases.example.com"), Optional.empty(),
            () -> java.time.Duration.ofDays(7)
        ).response(
            new RequestLine(RqMethod.HEAD, "/v1/providers/example/demo/1.0.0/download/linux/amd64"),
            Headers.EMPTY, Content.EMPTY
        ).get();
        MatcherAssert.assertThat(
            "the registry's answer is missing, so is ours",
            res.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the download answer is asked from the repository's remote",
            hosts.asked().get(0),
            new IsEqual<>(
                "https://registry.example.com/v1/providers/example/demo/1.0.0/download/linux/amd64"
            )
        );
    }

    private static TerraformProxySlice slice(final com.auto1.pantera.http.Slice handler) {
        return new TerraformProxySlice(handler);
    }

    @Test
    void defaultDownloadHosts() {
        MatcherAssert.assertThat(
            TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS,
            new IsEqual<>(
                Set.of(
                    "releases.hashicorp.com", "github.com", "objects.githubusercontent.com",
                    "release-assets.githubusercontent.com", "codeload.github.com"
                )
            )
        );
    }
}
