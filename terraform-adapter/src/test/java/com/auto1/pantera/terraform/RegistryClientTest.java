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
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.UpstreamStatusException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link RegistryClient}.
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class RegistryClientTest {

    /**
     * Provider versions path.
     */
    private static final String P_VERSIONS = "/v1/providers/example/demo/versions";

    /**
     * Provider dates path.
     */
    private static final String P_V2 = "/v2/providers/example/demo?include=provider-versions";

    /**
     * Module dates path.
     */
    private static final String M_V2 = "/v2/modules/example/vpc/aws?include=module-versions";

    /**
     * Provider download path.
     */
    private static final String P_DOWNLOAD =
        "/v1/providers/example/demo/2.0.0/download/linux/amd64";

    @Test
    void openTofuVersionsDatedByDiscovered() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_VERSIONS, "tofu-versions.json");
        final List<ProviderVersion> got = RegistryClientTest.client(up, new Tick())
            .providerVersions("example", "demo").get();
        MatcherAssert.assertThat("two versions", got.size(), new IsEqual<>(2));
        MatcherAssert.assertThat(
            "discovered is the date",
            got.get(0).released(),
            new IsEqual<>(Optional.of(Instant.parse("2026-01-02T03:04:05Z")))
        );
        MatcherAssert.assertThat(
            "protocols", got.get(1).protocols(), new IsEqual<>(List.of("5.0", "6.0"))
        );
        MatcherAssert.assertThat(
            "platforms",
            got.get(1).platforms(),
            new IsEqual<>(List.of(new Platform("linux", "amd64"), new Platform("darwin", "arm64")))
        );
        MatcherAssert.assertThat(
            "v2 is not asked when the list is dated",
            up.hits(RegistryClientTest.P_V2), new IsEqual<>(0)
        );
    }

    @Test
    void terraformVersionsDatedByV2() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .with(RegistryClientTest.P_V2, "v2-provider.json");
        final List<ProviderVersion> got = RegistryClientTest.client(up, new Tick())
            .providerVersions("example", "demo").get();
        MatcherAssert.assertThat(
            "first dated",
            got.get(0).released(),
            new IsEqual<>(Optional.of(Instant.parse("2026-03-01T10:00:00Z")))
        );
        MatcherAssert.assertThat(
            "second dated",
            got.get(1).released(),
            new IsEqual<>(Optional.of(Instant.parse("2026-04-01T10:00:00Z")))
        );
        MatcherAssert.assertThat(
            "only provider-versions entries count",
            got.get(2).released(), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void v2FailureLeavesUndated() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.INTERNAL_ERROR);
        final List<ProviderVersion> got = RegistryClientTest.client(up, new Tick())
            .providerVersions("example", "demo").get();
        MatcherAssert.assertThat("versions still listed", got.size(), new IsEqual<>(3));
        MatcherAssert.assertThat(
            "undated", got.get(0).released(), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void listingSaysWhenItsDatesCannotBeRead() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.INTERNAL_ERROR);
        MatcherAssert.assertThat(
            RegistryClientTest.client(up, new Tick()).providerListing("example", "demo").get()
                .dated(),
            new IsEqual<>(false)
        );
    }

    @Test
    void registryWithoutDatesIsNoFailure() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.NOT_FOUND);
        final RegistryClient client = RegistryClientTest.client(up, new Tick());
        MatcherAssert.assertThat(
            "a registry without the v2 API gives no dates: the list is dated as it is",
            client.providerListing("example", "demo").get().dated(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and a version without a date has none",
            client.providerRelease("example", "demo", "2.0.0").get(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void registryWithoutDatesIsAskedOnce() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.NOT_FOUND);
        final RegistryClient client = RegistryClientTest.client(up, new Tick());
        client.providerVersions("example", "demo").get();
        client.providerVersions("example", "demo").get();
        MatcherAssert.assertThat(
            "no dates is remembered as an answer", up.hits(RegistryClientTest.P_V2),
            new IsEqual<>(1)
        );
    }

    @Test
    void providerReleaseFailsWhileTheDatesCannotBeRead() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.INTERNAL_ERROR);
        final ExecutionException err = org.junit.jupiter.api.Assertions.assertThrows(
            ExecutionException.class,
            () -> RegistryClientTest.client(up, new Tick())
                .providerRelease("example", "demo", "2.0.0").get()
        );
        MatcherAssert.assertThat(
            err.getCause() instanceof RegistryClient.DatesUnavailable, new IsEqual<>(true)
        );
    }

    @Test
    void v2CachedTenMinutes() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .with(RegistryClientTest.P_V2, "v2-provider.json");
        final Tick clock = new Tick();
        final RegistryClient client = RegistryClientTest.client(up, clock);
        client.providerVersions("example", "demo").get();
        clock.advance(Duration.ofMinutes(9));
        client.providerVersions("Example", "DEMO").get();
        MatcherAssert.assertThat(
            "one v2 hit within ten minutes, keys are case-insensitive",
            up.hits(RegistryClientTest.P_V2), new IsEqual<>(1)
        );
        clock.advance(Duration.ofMinutes(2));
        client.providerVersions("example", "demo").get();
        MatcherAssert.assertThat(
            "asked again after expiry", up.hits(RegistryClientTest.P_V2), new IsEqual<>(2)
        );
    }

    @Test
    void releaseDatesCachedTenMinutes() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tofu-versions.json");
        final Tick clock = new Tick();
        final RegistryClient client = RegistryClientTest.client(up, clock);
        MatcherAssert.assertThat(
            "dated versions by version",
            client.providerReleases("example", "demo").get().get("1.1.0"),
            new IsEqual<>(Instant.parse("2026-02-03T00:00:00Z"))
        );
        clock.advance(Duration.ofMinutes(9));
        client.providerReleases("Example", "DEMO").get();
        MatcherAssert.assertThat(
            "one listing within ten minutes, keys are case-insensitive",
            up.hits(RegistryClientTest.P_VERSIONS), new IsEqual<>(1)
        );
        clock.advance(Duration.ofMinutes(2));
        client.providerReleases("example", "demo").get();
        MatcherAssert.assertThat(
            "asked again after expiry", up.hits(RegistryClientTest.P_VERSIONS), new IsEqual<>(2)
        );
    }

    @Test
    void releaseDatesOfManyProvidersLoadedWithAnswersAlreadyComplete() throws Exception {
        // Every answer of this registry is complete before it is returned, so
        // a release-date load runs its v2 lookup inside the load itself: the
        // two must not share a cache, whose table grows while it loads.
        final Slice up = (line, headers, body) -> {
            final String path = line.uri().getPath();
            final String text;
            if (path.startsWith("/v1/providers/")) {
                text = "{\"versions\":[{\"version\":\"2.0.0\"}]}";
            } else {
                text = "{\"included\":[{\"type\":\"provider-versions\",\"attributes\":"
                    + "{\"version\":\"2.0.0\",\"published-at\":\"2026-03-01T10:00:00Z\"}}]}";
            }
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok().body(text.getBytes(StandardCharsets.UTF_8)).build()
            );
        };
        final RegistryClient client = RegistryClientTest.client(up, new Tick());
        // A versions list caches its v2 dates alone, as the versions route
        // does: the next table growth of a shared cache then falls inside a
        // release-date load ("Recursive update").
        client.providerVersions("example", "listed").get();
        for (int idx = 0; idx < 64; idx = idx + 1) {
            MatcherAssert.assertThat(
                "the release date of provider " + idx,
                client.providerReleases("example", "demo" + idx).get().get("2.0.0"),
                new IsEqual<>(Instant.parse("2026-03-01T10:00:00Z"))
            );
        }
    }

    @Test
    void releaseDatesNotKeptWhileV2Fails() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.INTERNAL_ERROR);
        final Tick clock = new Tick();
        final RegistryClient client = RegistryClientTest.client(up, clock);
        MatcherAssert.assertThat(
            "undated while v2 fails",
            client.providerReleases("example", "demo").get().containsKey("2.0.0"),
            new IsEqual<>(false)
        );
        up.with(RegistryClientTest.P_V2, "v2-provider.json");
        clock.advance(Duration.ofSeconds(61));
        MatcherAssert.assertThat(
            "dated once v2 answers again, not ten minutes later",
            client.providerReleases("example", "demo").get().get("2.0.0"),
            new IsEqual<>(Instant.parse("2026-03-01T10:00:00Z"))
        );
    }

    @Test
    void failedV2CachedSixtySeconds() throws Exception {
        final Fake up = new Fake()
            .with(RegistryClientTest.P_VERSIONS, "tf-versions.json")
            .status(RegistryClientTest.P_V2, RsStatus.BAD_GATEWAY);
        final Tick clock = new Tick();
        final RegistryClient client = RegistryClientTest.client(up, clock);
        client.providerVersions("example", "demo").get();
        up.with(RegistryClientTest.P_V2, "v2-provider.json");
        clock.advance(Duration.ofSeconds(59));
        MatcherAssert.assertThat(
            "still undated inside the window",
            client.providerVersions("example", "demo").get().get(0).released(),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no second hit", up.hits(RegistryClientTest.P_V2), new IsEqual<>(1)
        );
        clock.advance(Duration.ofSeconds(2));
        MatcherAssert.assertThat(
            "retried after the window and dated",
            client.providerVersions("example", "demo").get().get(0).released().isPresent(),
            new IsEqual<>(true)
        );
    }

    @Test
    void openTofuModulesDatedByDiscovered() throws Exception {
        final Fake up = new Fake()
            .with("/v1/modules/example/vpc/aws/versions", "tofu-module-versions.json");
        final List<ModuleVersion> got = RegistryClientTest.client(up, new Tick())
            .moduleVersions("example", "vpc", "aws").get();
        MatcherAssert.assertThat(
            "discovered is the date",
            got.get(1).released(),
            new IsEqual<>(Optional.of(Instant.parse("2026-05-02T00:00:00Z")))
        );
        MatcherAssert.assertThat(
            "v2 is not asked", up.hits(RegistryClientTest.M_V2), new IsEqual<>(0)
        );
    }

    @Test
    void badFilenameRefused() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download-bad-filename.json");
        MatcherAssert.assertThat(
            RegistryClientTest.client(up, new Tick())
                .providerDownload("example", "demo", "2.0.0", "linux", "amd64").get(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void badShasumRefused() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download-bad-shasum.json");
        MatcherAssert.assertThat(
            RegistryClientTest.client(up, new Tick())
                .providerDownload("example", "demo", "2.0.0", "linux", "amd64").get(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void unknownSizeOversizedBodyIsUpstreamFailure() {
        final java.nio.ByteBuffer chunk = java.nio.ByteBuffer.allocate(1024 * 1024);
        final Fake up = new Fake().raw(
            RegistryClientTest.P_VERSIONS,
            ResponseBuilder.ok().body(
                new Content.From(
                    io.reactivex.Flowable.range(0, 20).map(
                        none -> chunk.duplicate()
                    )
                )
            ).build()
        );
        final ExecutionException err = org.junit.jupiter.api.Assertions.assertThrows(
            ExecutionException.class,
            () -> RegistryClientTest.client(up, new Tick())
                .providerVersions("example", "demo").get()
        );
        MatcherAssert.assertThat(
            "an upstream failure", err.getCause(), new IsInstanceOf(IOException.class)
        );
    }

    @Test
    void downloadInfoParsesSigningKeys() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download.json");
        final DownloadInfo info = RegistryClientTest.client(up, new Tick())
            .providerDownload("example", "demo", "2.0.0", "linux", "amd64").get().orElseThrow();
        MatcherAssert.assertThat(
            "filename", info.filename(),
            new IsEqual<>("terraform-provider-demo_2.0.0_linux_amd64.zip")
        );
        MatcherAssert.assertThat(
            "download url", info.downloadUrl(),
            new IsEqual<>(URI.create("https://releases.example.com/demo/2.0.0/p.zip"))
        );
        MatcherAssert.assertThat(
            "shasums url", info.shasumsUrl(),
            new IsEqual<>(URI.create("https://releases.example.com/demo/2.0.0/SHA256SUMS"))
        );
        MatcherAssert.assertThat(
            "signature url", info.shasumsSignatureUrl(),
            new IsEqual<>(
                Optional.of(URI.create("https://releases.example.com/demo/2.0.0/SHA256SUMS.sig"))
            )
        );
        MatcherAssert.assertThat("shasum lower-cased", info.shasum(), new IsEqual<>("abc0000000000000000000000000000000000000000000000000000000000123"));
        MatcherAssert.assertThat(
            "protocols", info.protocols(), new IsEqual<>(List.of("5.0"))
        );
        MatcherAssert.assertThat("one key", info.signingKeys().size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "key id", info.signingKeys().get(0).keyId(), new IsEqual<>("34365D9472D7468F")
        );
        MatcherAssert.assertThat(
            "armor",
            info.signingKeys().get(0).asciiArmor().startsWith("-----BEGIN PGP PUBLIC KEY BLOCK"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "raw kept", info.raw().getString("shasum"), new IsEqual<>("abc0000000000000000000000000000000000000000000000000000000000123".toUpperCase().replace("ABC", "ABC"))
        );
    }

    @Test
    void relativeUrlsResolved() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download-relative.json");
        final DownloadInfo info = RegistryClientTest.client(up, new Tick())
            .providerDownload("example", "demo", "2.0.0", "linux", "amd64").get().orElseThrow();
        MatcherAssert.assertThat(
            "absolute path", info.downloadUrl(),
            new IsEqual<>(URI.create("https://registry.example.com/files/p.zip"))
        );
        MatcherAssert.assertThat(
            "parent segment", info.shasumsUrl(),
            new IsEqual<>(
                URI.create(
                    "https://registry.example.com/v1/providers/example/demo/2.0.0/download/SHA256SUMS"
                )
            )
        );
        MatcherAssert.assertThat(
            "sibling", info.shasumsSignatureUrl(),
            new IsEqual<>(
                Optional.of(
                    URI.create(
                        "https://registry.example.com/v1/providers/example/demo/2.0.0/download/linux/SHA256SUMS.sig"
                    )
                )
            )
        );
    }

    @Test
    void nonHttpUrlRefused() throws Exception {
        final Fake up = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download-file-url.json");
        MatcherAssert.assertThat(
            "file: url makes the answer unusable",
            RegistryClientTest.client(up, new Tick())
                .providerDownload("example", "demo", "2.0.0", "linux", "amd64").get(),
            new IsEqual<>(Optional.empty())
        );
        final Fake plain = new Fake().with(RegistryClientTest.P_DOWNLOAD, "download.json");
        MatcherAssert.assertThat(
            "http url on an https registry is refused",
            new RegistryClient(
                plain.rewriting("https://releases", "http://releases"),
                new Tick(), URI.create("https://registry.example.com")
            ).providerDownload("example", "demo", "2.0.0", "linux", "amd64").get(),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "http url on an http registry is accepted",
            new RegistryClient(
                plain.rewriting("https://releases", "http://releases"),
                new Tick(), URI.create("http://registry.example.com")
            ).providerDownload("example", "demo", "2.0.0", "linux", "amd64").get().isPresent(),
            new IsEqual<>(true)
        );
    }

    @Test
    void moduleVersionsDated() throws Exception {
        final Fake up = new Fake()
            .with("/v1/modules/example/vpc/aws/versions", "module-versions.json")
            .with(RegistryClientTest.M_V2, "v2-module.json");
        final List<ModuleVersion> got = RegistryClientTest.client(up, new Tick())
            .moduleVersions("example", "vpc", "aws").get();
        MatcherAssert.assertThat("two versions", got.size(), new IsEqual<>(2));
        MatcherAssert.assertThat(
            "dated",
            got.get(0).released(),
            new IsEqual<>(Optional.of(Instant.parse("2026-05-01T00:00:00Z")))
        );
        MatcherAssert.assertThat(
            "undated", got.get(1).released(), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("version", got.get(1).version(), new IsEqual<>("3.1.0"));
    }

    @Test
    void moduleLocationFrom204Header() throws Exception {
        final Fake up = new Fake().raw(
            "/v1/modules/example/vpc/aws/3.0.0/download",
            ResponseBuilder.noContent()
                .header("X-Terraform-Get", "https://example.com/vpc.tar.gz").build()
        );
        MatcherAssert.assertThat(
            RegistryClientTest.client(up, new Tick())
                .moduleLocation("example", "vpc", "aws", "3.0.0").get(),
            new IsEqual<>(Optional.of("https://example.com/vpc.tar.gz"))
        );
    }

    @Test
    void moduleLocationFrom200Json() throws Exception {
        final Fake up = new Fake()
            .with("/v1/modules/example/vpc/aws/3.0.0/download", "module-location.json");
        MatcherAssert.assertThat(
            RegistryClientTest.client(up, new Tick())
                .moduleLocation("example", "vpc", "aws", "3.0.0").get(),
            new IsEqual<>(Optional.of("git::https://example.com/vpc.git?ref=v3.0.0"))
        );
    }

    @Test
    void upstreamNotFoundIsCarriedAsStatus() {
        final Fake up = new Fake().status(RegistryClientTest.P_VERSIONS, RsStatus.NOT_FOUND);
        final ExecutionException err = org.junit.jupiter.api.Assertions.assertThrows(
            ExecutionException.class,
            () -> RegistryClientTest.client(up, new Tick())
                .providerVersions("example", "demo").get()
        );
        MatcherAssert.assertThat(
            "status travels for UpstreamMiss", err.getCause(),
            new IsInstanceOf(UpstreamStatusException.class)
        );
        MatcherAssert.assertThat(
            "404", ((UpstreamStatusException) err.getCause()).status(), new IsEqual<>(404)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "..", "a/b", "a%2fb", "a b", "-a", "", "a?x=1", "a#b", "é", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    })
    void invalidSegmentsRefused(final String bad) {
        final Fake up = new Fake().with(RegistryClientTest.P_VERSIONS, "tf-versions.json");
        final RegistryClient client = RegistryClientTest.client(up, new Tick());
        for (final Runnable call : List.<Runnable>of(
            () -> client.providerVersions(bad, "demo"),
            () -> client.providerVersions("example", bad),
            () -> client.moduleVersions("example", bad, "aws"),
            () -> client.moduleVersions("example", "vpc", bad),
            () -> client.providerDownload("example", "demo", bad, "linux", "amd64"),
            () -> client.providerDownload("example", "demo", "1.0.0", bad, "amd64"),
            () -> client.providerDownload("example", "demo", "1.0.0", "linux", bad),
            () -> client.moduleLocation("example", "vpc", "aws", bad)
        )) {
            org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, call::run, "refused: " + bad
            );
        }
        MatcherAssert.assertThat("nothing was sent", up.total(), new IsEqual<>(0));
    }

    @Test
    void dotsRefusedInNamesButNotVersions() {
        final RegistryClient client = RegistryClientTest.client(new Fake(), new Tick());
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class, () -> client.providerVersions("a.b", "demo")
        );
        MatcherAssert.assertThat(
            "a dotted version is fine",
            client.moduleLocation("example", "vpc", "aws", "1.0.0-rc.1+b2").isDone(),
            new IsEqual<>(true)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"1..0", "1.0/../x", "1.0%2e", "v1 0", ".1", "1.0_x"})
    void invalidVersionsRefused(final String bad) {
        final RegistryClient client = RegistryClientTest.client(new Fake(), new Tick());
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> client.moduleLocation("example", "vpc", "aws", bad)
        );
    }

    @Test
    void oversizedOrMalformedJsonIsUpstreamFailure() throws Exception {
        final byte[] big = new byte[RegistryClient.MAX_JSON + 1024];
        java.util.Arrays.fill(big, (byte) ' ');
        final Fake up = new Fake()
            .raw(
                RegistryClientTest.P_VERSIONS,
                ResponseBuilder.ok().body(big).build()
            )
            .raw(
                "/v1/modules/example/vpc/aws/versions",
                ResponseBuilder.ok().body("{not json".getBytes(StandardCharsets.UTF_8)).build()
            )
            .raw(
                "/v1/modules/example/vpc/aws/3.0.0/download",
                ResponseBuilder.ok().body("[1,2]".getBytes(StandardCharsets.UTF_8)).build()
            );
        final RegistryClient client = RegistryClientTest.client(up, new Tick());
        for (final CompletableFuture<?> call : List.<CompletableFuture<?>>of(
            client.providerVersions("example", "demo"),
            client.moduleVersions("example", "vpc", "aws"),
            client.moduleLocation("example", "vpc", "aws", "3.0.0")
        )) {
            final ExecutionException err = org.junit.jupiter.api.Assertions.assertThrows(
                ExecutionException.class, call::get
            );
            MatcherAssert.assertThat(
                "an upstream failure, not a parse exception: " + err.getCause(),
                err.getCause(), new IsInstanceOf(IOException.class)
            );
        }
    }

    private static RegistryClient client(final Slice up, final Clock clock) {
        return new RegistryClient(up, clock, URI.create("https://registry.example.com"));
    }

    /**
     * Movable clock.
     * @since 2.2.21
     */
    private static final class Tick extends Clock {
        /**
         * Now.
         */
        private final AtomicReference<Instant> now =
            new AtomicReference<>(Instant.parse("2026-06-01T00:00:00Z"));

        void advance(final Duration by) {
            this.now.updateAndGet(val -> val.plus(by));
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now.get();
        }
    }

    /**
     * Fake upstream registry.
     * @since 2.2.21
     */
    private static final class Fake implements Slice {
        /**
         * Answers by path with query.
         */
        private final Map<String, java.util.function.Supplier<Response>> answers = new HashMap<>();

        /**
         * Requests seen.
         */
        private final List<String> seen = new ArrayList<>();

        /**
         * Text replaced in fixture bodies.
         */
        private String[] swap;

        Fake with(final String path, final String fixture) {
            try (var in = RegistryClientTest.class
                .getResourceAsStream("/registry/" + fixture)) {
                final String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                this.answers.put(
                    path,
                    () -> ResponseBuilder.ok().body(
                        this.swapped(text).getBytes(StandardCharsets.UTF_8)
                    ).build()
                );
            } catch (final IOException ex) {
                throw new IllegalStateException(ex);
            }
            return this;
        }

        Fake status(final String path, final RsStatus code) {
            this.answers.put(path, () -> ResponseBuilder.from(code).build());
            return this;
        }

        Fake raw(final String path, final Response rsp) {
            this.answers.put(path, () -> rsp);
            return this;
        }

        Fake rewriting(final String from, final String to) {
            this.swap = new String[]{from, to};
            return this;
        }

        private String swapped(final String text) {
            return this.swap == null ? text : text.replace(this.swap[0], this.swap[1]);
        }

        synchronized int hits(final String path) {
            return (int) this.seen.stream().filter(path::equals).count();
        }

        synchronized int total() {
            return this.seen.size();
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String key = line.uri().getRawPath()
                + (line.uri().getRawQuery() == null ? "" : "?" + line.uri().getRawQuery());
            synchronized (this) {
                this.seen.add(key);
            }
            final Response res = this.answers.getOrDefault(
                key.toLowerCase(java.util.Locale.ROOT),
                () -> ResponseBuilder.notFound().build()
            ).get();
            return CompletableFuture.completedFuture(res);
        }
    }
}
