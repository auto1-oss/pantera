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
package com.auto1.pantera.docker.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.docker.Catalog;
import com.auto1.pantera.docker.Digest;
import com.auto1.pantera.docker.ManifestReference;
import com.auto1.pantera.docker.http.DigestHeader;
import com.auto1.pantera.docker.manifest.Manifest;
import com.auto1.pantera.docker.misc.Pagination;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.client.auth.GenericAuthenticator;
import com.auto1.pantera.http.client.auth.UpstreamAuthDeniedException;
import com.auto1.pantera.http.headers.WwwAuthenticate;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import org.hamcrest.MatcherAssert;
import org.hamcrest.collection.IsEmptyIterable;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringStartsWith;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests for {@link ProxyManifests}.
 */
class ProxyManifestsTest {

    @Test
    void shouldGetManifest() {
        final byte[] data = "{ \"schemaVersion\": 2 }".getBytes();
        final String digest = "sha256:123";
        final Optional<Manifest> found = new ProxyManifests(
            (line, headers, body) -> {
                if (!line.toString().startsWith("GET /v2/test/manifests/abc ")) {
                    throw new IllegalArgumentException();
                }
                return ResponseBuilder.ok()
                    .header(new DigestHeader(new Digest.FromString(digest)))
                    .body(data)
                    .completedFuture();
            }, "test"
        ).get(ManifestReference.from("abc")).toCompletableFuture().join();
        Assertions.assertTrue(found.isPresent());
        final Manifest manifest = found.orElseThrow();
        Assertions.assertEquals(digest, manifest.digest().string());
        final Content content = manifest.content();
        Assertions.assertArrayEquals(data, content.asBytes());
        Assertions.assertEquals(Optional.of((long) data.length), content.size());

    }

    @Test
    void findsNothingWhereTheTokenServiceRefuses() {
        final Slice remote = new AuthClientSlice(
            (line, headers, body) -> ResponseBuilder.unauthorized()
                .header(
                    new WwwAuthenticate(
                        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\","
                            + "scope=\"repository:acme/missing:pull\""
                    )
                )
                .completedFuture(),
            new GenericAuthenticator(
                Authenticator.ANONYMOUS,
                headers -> CompletableFuture.failedFuture(
                    new UpstreamAuthDeniedException(
                        "[{\"code\":\"DENIED\",\"message\":\"requested access to the resource is denied\"}]"
                    )
                )
            )
        );
        MatcherAssert.assertThat(
            "a manifest read finds nothing",
            new ProxyManifests(remote, "acme/missing").get(ManifestReference.from("latest"))
                .toCompletableFuture().join().isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a tag check finds no digest",
            new ProxyManifests(remote, "acme/missing").digest(ManifestReference.from("latest"))
                .toCompletableFuture().join().isPresent(),
            new IsEqual<>(false)
        );
    }

    @Test
    void shouldGetEmptyWhenNotFound() {
        final Optional<Manifest> found = new ProxyManifests(
            (line, headers, body) -> {
                if (!line.toString().startsWith("GET /v2/my-test/manifests/latest ")) {
                    throw new IllegalArgumentException();
                }
                return ResponseBuilder.notFound().completedFuture();
            }, "my-test"
        ).get(ManifestReference.from("latest")).toCompletableFuture().join();
        Assertions.assertFalse(found.isPresent());
    }

    @Test
    void namesTheDigestOfAReferenceWithAHead() {
        final AtomicReference<String> asked = new AtomicReference<>();
        final Optional<Digest> found = new ProxyManifests(
            (line, headers, body) -> {
                asked.set(line.toString());
                return ResponseBuilder.ok()
                    .header(new DigestHeader(new Digest.FromString("sha256:123")))
                    .completedFuture();
            }, "test"
        ).digest(ManifestReference.from("abc")).join();
        MatcherAssert.assertThat(
            "the upstream is asked with a HEAD",
            asked.get(), new StringStartsWith("HEAD /v2/test/manifests/abc ")
        );
        MatcherAssert.assertThat(
            "the digest it names is the answer",
            found.map(Digest::string), new IsEqual<>(Optional.of("sha256:123"))
        );
    }

    @Test
    void readsTheManifestWhenTheHeadNamesNoDigest() {
        final Optional<Digest> found = new ProxyManifests(
            (line, headers, body) -> {
                final CompletionStage<com.auto1.pantera.http.Response> res;
                if (line.method() == RqMethod.HEAD) {
                    res = ResponseBuilder.ok().completedFuture();
                } else {
                    res = ResponseBuilder.ok()
                        .header(new DigestHeader(new Digest.FromString("sha256:456")))
                        .body("{}".getBytes())
                        .completedFuture();
                }
                return res.toCompletableFuture();
            }, "test"
        ).digest(ManifestReference.from("abc")).join();
        MatcherAssert.assertThat(
            found.map(Digest::string), new IsEqual<>(Optional.of("sha256:456"))
        );
    }

    @Test
    void namesNoDigestForAReferenceTheUpstreamDoesNotHave() {
        MatcherAssert.assertThat(
            new ProxyManifests(
                (line, headers, body) -> ResponseBuilder.notFound().completedFuture(), "test"
            ).digest(ManifestReference.from("abc")).join(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void failsWhenTheUpstreamFails() {
        Assertions.assertThrows(
            java.util.concurrent.CompletionException.class,
            () -> new ProxyManifests(
                (line, headers, body) -> ResponseBuilder.internalError().completedFuture(),
                "test"
            ).digest(ManifestReference.from("abc")).join()
        );
    }

    @Test
    void shouldSendRequestCatalogFromRemote() {
        final String name = "my-alpine";
        final int limit = 123;
        final AtomicReference<RequestLine> cline = new AtomicReference<>();
        final AtomicReference<Iterable<Header>> cheaders;
        cheaders = new AtomicReference<>();
        final AtomicReference<byte[]> cbody = new AtomicReference<>();
        new ProxyDocker(
            "test_registry",
            (line, headers, body) -> {
                cline.set(line);
                cheaders.set(headers);
                return new Content.From(body).asBytesFuture().thenApply(
                    bytes -> {
                        cbody.set(bytes);
                        return ResponseBuilder.ok().build();
                    }
                );
            }
        ).catalog(Pagination.from(name, limit)).join();
        MatcherAssert.assertThat(
            "Sends expected line to remote",
            cline.get().toString(),
            new StringStartsWith(String.format("GET /v2/_catalog?n=%d&last=%s ", limit, name))
        );
        MatcherAssert.assertThat(
            "Sends no headers to remote",
            cheaders.get(),
            new IsEmptyIterable<>()
        );
        Assertions.assertEquals(0, cbody.get().length, "Sends no body to remote");
    }

    @Test
    void shouldReturnCatalogFromRemote() {
        final byte[] bytes = "{\"repositories\":[\"one\",\"two\"]}".getBytes();
        Assertions.assertArrayEquals(
            bytes,
            new ProxyDocker(
                "test_registry",
                (line, headers, body) -> ResponseBuilder.ok().body(bytes).completedFuture()
            ).catalog(Pagination.empty()).thenCompose(
                catalog -> catalog.json().asBytesFuture()
            ).join()
        );
    }

    @Test
    void shouldFailReturnCatalogWhenRemoteRespondsWithNotOk() {
        final CompletionStage<Catalog> stage = new ProxyDocker(
            "test_registry",
            (line, headers, body) -> ResponseBuilder.notFound().completedFuture()
        ).catalog(Pagination.empty());
        Assertions.assertThrows(
            Exception.class,
            () -> stage.toCompletableFuture().join()
        );
    }
}
