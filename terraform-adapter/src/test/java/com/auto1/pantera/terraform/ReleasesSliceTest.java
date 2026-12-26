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
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.LastModified;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import io.reactivex.Flowable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.hamcrest.core.StringStartsWith;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link ReleasesSlice}, through the routes of
 * {@link TerraformProxySlice}, on a {@link FileStorage}: a file of a HashiCorp
 * release is served only when the release's {@code SHA256SUMS} is signed by
 * a key an admin pre-seeded and lists the file with the file's sum; the
 * keyring is never written.
 *
 * @since 2.2.21
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.AvoidDuplicateLiterals"})
final class ReleasesSliceTest {

    /**
     * Now, as the cooldown of the tests sees it.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    /**
     * Scope of HashiCorp's keys for releases: the one the registry's
     * {@code hashicorp} providers pin their key in.
     */
    private static final String SCOPE = "terraform:registry.terraform.io/hashicorp";

    /**
     * Directory of the release under the repository.
     */
    private static final String DIR = "releases/terraform/1.6.6/";

    /**
     * Package of linux_amd64.
     */
    private static final String ZIP = "terraform_1.6.6_linux_amd64.zip";

    /**
     * Package of darwin_arm64.
     */
    private static final String MAC_ZIP = "terraform_1.6.6_darwin_arm64.zip";

    /**
     * Debian package of the release.
     */
    private static final String DEB = "terraform_1.6.6-1_amd64.deb";

    /**
     * Sums of the release.
     */
    private static final String SUMS = "terraform_1.6.6_SHA256SUMS";

    /**
     * Signature of the sums.
     */
    private static final String SIG = ReleasesSliceTest.SUMS + ".sig";

    /**
     * Signature of the sums, named after the key that made it.
     */
    private static final String KEYED = ReleasesSliceTest.SUMS + ".72D7468F.sig";

    /**
     * Upstream directory of the release.
     */
    private static final String UPSTREAM = "https://releases.hashicorp.com/terraform/1.6.6/";

    /**
     * What a refusal for a missing key tells the admin.
     */
    private static final String PRESEED =
        "pre-seed HashiCorp's key in the PGP keyring under scope terraform:registry.terraform.io/hashicorp";

    /**
     * HashiCorp's key.
     */
    private static TestPgpKeys hashicorp;

    /**
     * A key nobody trusts.
     */
    private static TestPgpKeys stranger;

    /**
     * Directory of the storage.
     */
    @TempDir
    Path dir;

    @BeforeAll
    static void keys() {
        ReleasesSliceTest.hashicorp = TestPgpKeys.generate("security@hashicorp.example.com");
        ReleasesSliceTest.stranger = TestPgpKeys.generate("stranger@example.com");
    }

    @Test
    void zipVerifiedAndStored() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the package's bytes", res.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "the package is stored", fix.stored(ZIP), new IsEqual<>(Optional.of(Fixture.content(ZIP)))
        );
        MatcherAssert.assertThat(
            "the checked sums are stored", fix.stored(SUMS), new IsEqual<>(Optional.of(fix.sums()))
        );
        MatcherAssert.assertThat(
            "with their signature", fix.stored(SIG).isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the verified sum is kept beside the package",
            fix.stored(ZIP + ".sha256").map(String::strip),
            new IsEqual<>(Optional.of(ProviderPackageSliceTest.Fixture.sha(Fixture.content(ZIP))))
        );
        MatcherAssert.assertThat(
            "fetched from releases.hashicorp.com once",
            fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "cooldown judged the release by the date of its SHA256SUMS",
            fix.cooldown.judged(), new IsEqual<>(List.of(NOW.minus(Duration.ofDays(30))))
        );
        MatcherAssert.assertThat(
            "under the name of its search row",
            fix.cooldown.evaluated(), new IsEqual<>(List.of("terraform 1.6.6"))
        );
        final ArtifactEvent event = fix.awaitEvent();
        MatcherAssert.assertThat(
            "one row for the release",
            String.join(
                " ", event.repoType(), event.repoName(), event.artifactName(),
                event.artifactVersion(), String.valueOf(event.size()), event.pathPrefix()
            ),
            new IsEqual<>(
                String.format(
                    "terraform-proxy tf terraform 1.6.6 %d releases/terraform/1.6.6",
                    Fixture.content(ZIP).length()
                )
            )
        );
        MatcherAssert.assertThat(
            "the release date cooldown judged",
            event.releaseDate(),
            new IsEqual<>(Optional.of(NOW.minus(Duration.ofDays(30)).toEpochMilli()))
        );
        MatcherAssert.assertThat(
            "the verified sum",
            event.checksum(),
            new IsEqual<>(ProviderPackageSliceTest.Fixture.sha(Fixture.content(ZIP)))
        );
    }

    @Test
    void debListedInShasumsServed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        final ProviderPackageSliceTest.Answer res = fix.ask(DEB);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the package's bytes", res.text(), new IsEqual<>(Fixture.content(DEB))
        );
        fix.awaitStored(DEB);
        final ArtifactEvent event = fix.awaitEvent();
        MatcherAssert.assertThat(
            "one row for the release",
            event.artifactName() + " " + event.artifactVersion(),
            new IsEqual<>("terraform 1.6.6")
        );
    }

    @Test
    void fileNotInShasums404() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        final String other = "terraform_1.6.6_linux_386.zip";
        fix.unlisted(other);
        for (final String file : List.of(other, "README.txt", ZIP + ".sha256")) {
            final ProviderPackageSliceTest.Answer res = fix.ask(file);
            MatcherAssert.assertThat(file, res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
            MatcherAssert.assertThat(
                "why " + file, res.reason(), new IsEqual<>(Optional.of("not_found"))
            );
            MatcherAssert.assertThat(
                "never fetched: " + file, fix.hosts.count(UPSTREAM + file), new IsEqual<>(0L)
            );
            MatcherAssert.assertThat(
                "never stored: " + file, fix.stored(file), new IsEqual<>(Optional.empty())
            );
        }
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void sidecarOfAStoredFileNeverServed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP + ".sha256");
        MatcherAssert.assertThat(
            "the cache writer's sum is not a file of the release",
            res.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
    }

    @Test
    void forgedZipBrokenOffAndNotStored() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.answer(ZIP, ReleasesSliceTest::forged);
        final Response res = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        MatcherAssert.assertThat(
            "the head went out", res.status(), new IsEqual<>(RsStatus.OK)
        );
        final ProviderPackageSliceTest.Received got =
            ProviderPackageSliceTest.Received.of(res.body()).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("broken off", got.error().isPresent(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "the client has fewer bytes than the file", got.size() < 3000L, new IsEqual<>(true)
        );
        Thread.sleep(200L);
        MatcherAssert.assertThat(
            "nothing stored", fix.stored(ZIP), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void openTofuRemoteReadsTheTerraformRegistryScope() throws Exception {
        final Fixture fix = this.fixture();
        fix.registry = URI.create("https://registry.opentofu.org");
        fix.keyring.add(
            "terraform:registry.opentofu.org/hashicorp", ReleasesSliceTest.hashicorp.armored(),
            "HashiCorp", "admin"
        );
        final ProviderPackageSliceTest.Answer other = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "a key in the scope of the repository's own remote does not verify a release",
            other.reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "refused", other.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        fix.preseed();
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "the key of " + SCOPE + " verifies a release of an OpenTofu-remote repository",
            res.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the package's bytes", res.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        fix.awaitStored(ZIP);
    }

    @Test
    void noPreseededKey403() throws Exception {
        final Fixture fix = this.fixture();
        for (final String file : List.of(ZIP, SUMS, SIG, KEYED)) {
            final ProviderPackageSliceTest.Answer res = fix.ask(file);
            MatcherAssert.assertThat(file, res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
            MatcherAssert.assertThat(
                "why " + file, res.reason(), new IsEqual<>(Optional.of("untrusted_key"))
            );
            MatcherAssert.assertThat(
                "what to do " + file, res.text(), new StringContains(PRESEED)
            );
        }
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void providerPinTrustsReleases() throws Exception {
        final Fixture fix = this.fixture();
        fix.registry = URI.create("https://registry.terraform.io");
        fix.window = Duration.ZERO;
        final String dir = "/terraform-provider-demo/1.0.0/";
        final String zip = "terraform-provider-demo_1.0.0_linux_amd64.zip";
        final String sums = "terraform-provider-demo_1.0.0_SHA256SUMS";
        final String sum = ProviderPackageSliceTest.Fixture.sha(Fixture.content(zip));
        final byte[] listed = (sum + "  " + zip + "\n").getBytes(StandardCharsets.US_ASCII);
        fix.paths.put(dir + sums, () -> ResponseBuilder.ok().body(listed).build());
        fix.paths.put(
            dir + sums + ".sig",
            () -> ResponseBuilder.ok().body(ReleasesSliceTest.hashicorp.sign(listed)).build()
        );
        final String files = "https://releases.hashicorp.com" + dir;
        fix.hosts.serve(
            "registry.terraform.io",
            (line, headers, body) -> CompletableFuture.completedFuture(
                "/v1/providers/hashicorp/demo/1.0.0/download/linux/amd64".equals(
                    line.uri().getPath()
                ) ? ResponseBuilder.ok().jsonBody(
                    Json.createObjectBuilder()
                        .add("protocols", Json.createArrayBuilder().add("5.0"))
                        .add("os", "linux")
                        .add("arch", "amd64")
                        .add("filename", zip)
                        .add("download_url", files + zip)
                        .add("shasums_url", files + sums)
                        .add("shasums_signature_url", files + sums + ".sig")
                        .add("shasum", sum)
                        .add(
                            "signing_keys",
                            Json.createObjectBuilder().add(
                                "gpg_public_keys",
                                Json.createArrayBuilder().add(
                                    Json.createObjectBuilder()
                                        .add("key_id", ReleasesSliceTest.hashicorp.keyIdHex())
                                        .add(
                                            "ascii_armor",
                                            new String(
                                                ReleasesSliceTest.hashicorp.armored(),
                                                StandardCharsets.US_ASCII
                                            )
                                        )
                                )
                            )
                        ).build()
                ).build() : ResponseBuilder.notFound().build()
            )
        );
        MatcherAssert.assertThat(
            "a provider of the hashicorp namespace is served",
            fix.askPath("/v1/providers/hashicorp/demo/1.0.0/download/linux/amd64").status(),
            new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "and HashiCorp's key is pinned on first use in the provider scope",
            fix.keyring.trustedKeys(SCOPE).size(), new IsEqual<>(1)
        );
        final ProviderPackageSliceTest.Answer release = fix.ask(SUMS);
        MatcherAssert.assertThat(
            "the pin trusts releases", release.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "still the one pinned key", fix.keyring.trustedKeys(SCOPE).size(), new IsEqual<>(1)
        );
    }

    @Test
    void releasesNeverPin() throws Exception {
        final Fixture fix = this.fixture();
        final ProviderPackageSliceTest.Answer res = fix.ask(SUMS);
        MatcherAssert.assertThat(res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
        MatcherAssert.assertThat("what to do", res.text(), new StringContains(PRESEED));
        MatcherAssert.assertThat("no key offered", fix.keyring.offers(), new IsEqual<>(0));
        MatcherAssert.assertThat("no key stored", fix.keyring.all(), new IsEqual<>(List.of()));
        MatcherAssert.assertThat(
            "the scope stays empty", fix.keyring.trustedKeys(SCOPE), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat("no scope marked", fix.keyring.marks(), new IsEqual<>(List.of()));
    }

    @Test
    void droppedKeyRefusesWhatIsNotCached() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        fix.keyring.drop(SCOPE, ReleasesSliceTest.hashicorp.keyIdHex(), false, "admin");
        final int asked = fix.hosts.asked().size();
        final ProviderPackageSliceTest.Answer mac = fix.ask(MAC_ZIP);
        MatcherAssert.assertThat(
            "the stored sums are checked again", mac.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "why", mac.reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + MAC_ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "nothing is asked upstream", fix.hosts.asked().size(), new IsEqual<>(asked)
        );
        final ProviderPackageSliceTest.Answer zip = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "a stored package was checked when it was stored",
            zip.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "its bytes", zip.text(), new IsEqual<>(Fixture.content(ZIP))
        );
    }

    @Test
    void unreadableStoredShasums503() throws Exception {
        final Fixture fix = this.fixture(
            new Storage.Wrap(new FileStorage(this.dir)) {
                @Override
                public CompletableFuture<Content> value(final Key key) {
                    final CompletableFuture<Content> res;
                    if (key.string().endsWith(SUMS)) {
                        res = CompletableFuture.failedFuture(
                            new UncheckedIOException(new IOException("the disk is gone"))
                        );
                    } else {
                        res = super.value(key);
                    }
                    return res;
                }
            }
        );
        fix.preseed();
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "the cache cannot be read", res.status(), new IsEqual<>(RsStatus.SERVICE_UNAVAILABLE)
        );
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("storage_unavailable"))
        );
        MatcherAssert.assertThat(
            "the upstream is not blamed nor asked",
            fix.hosts.asked(), new IsEqual<>(List.of())
        );
    }

    @Test
    void pendingKeyNeverCreated() throws Exception {
        final Fixture fix = this.fixture();
        for (final String file : List.of(ZIP, SUMS, SIG, KEYED)) {
            fix.ask(file);
        }
        fix.signer = null;
        MatcherAssert.assertThat(
            "an unsigned release is refused",
            fix.ask(SUMS).reason(), new IsEqual<>(Optional.of("unsigned"))
        );
        fix.ask(ZIP);
        MatcherAssert.assertThat("no key offered", fix.keyring.offers(), new IsEqual<>(0));
        MatcherAssert.assertThat("no key stored", fix.keyring.all(), new IsEqual<>(List.of()));
        MatcherAssert.assertThat("no scope marked", fix.keyring.marks(), new IsEqual<>(List.of()));
        fix.preseed();
        fix.signer = ReleasesSliceTest.stranger;
        final ProviderPackageSliceTest.Answer res = fix.ask(SUMS);
        MatcherAssert.assertThat(
            "a stranger's signature is refused",
            res.reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "only the pre-seeded key is held",
            fix.keyring.all().size(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "still nothing offered", fix.keyring.offers(), new IsEqual<>(0)
        );
    }

    @Test
    void unsignedNeverServedEvenWhereAllowed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.keyring.setMark(SCOPE, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin");
        fix.signer = null;
        for (final String file : List.of(ZIP, SUMS)) {
            final ProviderPackageSliceTest.Answer res = fix.ask(file);
            MatcherAssert.assertThat(file, res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
            MatcherAssert.assertThat(
                "why " + file, res.reason(), new IsEqual<>(Optional.of("unsigned"))
            );
        }
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void wronglySignedShasums403() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.forgedSignature = true;
        final ProviderPackageSliceTest.Answer tampered = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "signed over other bytes", tampered.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "why", tampered.reason(), new IsEqual<>(Optional.of("tampered"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void keyringUnavailable503() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.keyring.breakDown();
        final ProviderPackageSliceTest.Answer res = fix.ask(SUMS);
        MatcherAssert.assertThat(
            "unavailable", res.status(), new IsEqual<>(RsStatus.SERVICE_UNAVAILABLE)
        );
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("keyring_unavailable"))
        );
    }

    @Test
    void youngRelease403() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("blocked", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "cooldown marker",
            res.response().headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "under the name of its search row",
            fix.cooldown.evaluated(), new IsEqual<>(List.of("terraform 1.6.6"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void undatedReleaseServed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.released = Optional.empty();
        MatcherAssert.assertThat(
            "a release whose SHA256SUMS has no Last-Modified is allowed",
            fix.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "and stored", fix.stored(ZIP), new IsEqual<>(Optional.of(Fixture.content(ZIP)))
        );
    }

    @Test
    void cooldownFailureFailsClosed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.cooldown.breakDown();
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
    }

    @Test
    void uncheckedCooldownFailsClosed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.cooldown.openBreaker();
        final ProviderPackageSliceTest.Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
    }

    @Test
    void storedShasumsDatedAgainForCooldown() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        MatcherAssert.assertThat(
            "the sums are served", fix.ask(SUMS).status(), new IsEqual<>(RsStatus.OK)
        );
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final ProviderPackageSliceTest.Answer fresh = this.fixture(fix).ask(ZIP);
        MatcherAssert.assertThat(
            "a restarted node asks the date of the stored sums again and blocks",
            fresh.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
    }

    @Test
    void storedFileWithCooldownOffAsksNobodyAndReadsOnce() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final Fixture node = this.fixture(fix);
        node.window = Duration.ZERO;
        node.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        node.storage.reset();
        MatcherAssert.assertThat(
            "served", node.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat("one storage read", node.storage.calls(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "nobody is asked", node.hosts.asked(), new IsEqual<>(List.of())
        );
    }

    @Test
    void storedFileRefusedWhenItsReleaseIsInsideTheWindowNow() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final Fixture node = this.fixture(fix);
        final ProviderPackageSliceTest.Answer res = node.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "cooldown marker",
            res.response().headers().values("X-Pantera-Cooldown"),
            new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the stored file stays", node.stored(ZIP),
            new IsEqual<>(Optional.of(Fixture.content(ZIP)))
        );
        MatcherAssert.assertThat(
            "the file is not fetched again", node.hosts.count(UPSTREAM + ZIP), new IsEqual<>(0L)
        );
    }

    @Test
    void storedFileOfUndatedReleaseServed() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.released = Optional.empty();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "no date: allowed", this.fixture(fix).ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void storedFileServedWhenCooldownCannotCheck() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        fix.window = Duration.ZERO;
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final Fixture node = this.fixture(fix);
        node.window = Duration.ofDays(7);
        node.cooldown.breakDown();
        MatcherAssert.assertThat(
            "a failed check serves a stored file",
            node.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
        final Fixture open = this.fixture(fix);
        open.window = Duration.ofDays(7);
        open.cooldown.openBreaker();
        MatcherAssert.assertThat(
            "so does an open breaker", open.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void sumsServedAfterTheCheck() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        final ProviderPackageSliceTest.Answer sums = fix.ask(SUMS);
        MatcherAssert.assertThat("served", sums.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("the sums", sums.text(), new IsEqual<>(fix.sums()));
        MatcherAssert.assertThat(
            "stored", fix.stored(SUMS), new IsEqual<>(Optional.of(fix.sums()))
        );
        final ProviderPackageSliceTest.Answer sig = fix.ask(SIG);
        MatcherAssert.assertThat("the signature", sig.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "as stored", Optional.of(sig.text()), new IsEqual<>(fix.stored(SIG))
        );
        MatcherAssert.assertThat(
            "the signature was fetched once", fix.hosts.count(UPSTREAM + SIG), new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "no cooldown on the sums", fix.cooldown.evaluated(), new IsEqual<>(List.of())
        );
    }

    @Test
    void keySuffixedSigAccepted() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.plain = false;
        final ProviderPackageSliceTest.Answer sig = fix.ask(KEYED);
        MatcherAssert.assertThat("served", sig.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "a signature", sig.text(), new StringStartsWith("-----BEGIN PGP SIGNATURE-----")
        );
        MatcherAssert.assertThat(
            "stored as checked", Optional.of(sig.text()), new IsEqual<>(fix.stored(KEYED))
        );
        MatcherAssert.assertThat(
            "the sums it signs are stored", fix.stored(SUMS), new IsEqual<>(Optional.of(fix.sums()))
        );
        final Fixture other = this.fixture(new InMemoryStorage());
        other.preseed();
        other.plain = false;
        other.signer = ReleasesSliceTest.stranger;
        MatcherAssert.assertThat(
            "a key-suffixed signature of a stranger is refused",
            other.ask(KEYED).reason(), new IsEqual<>(Optional.of("untrusted_key"))
        );
    }

    @Test
    void cacheHitOneStorageRead() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final int asked = fix.hosts.asked().size();
        fix.keyring.breakDown();
        fix.cooldown.breakDown();
        fix.storage.reset();
        final ProviderPackageSliceTest.Answer zip = fix.ask(ZIP);
        MatcherAssert.assertThat("served", zip.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the stored bytes", zip.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        MatcherAssert.assertThat(
            "one storage read for the package", fix.storage.calls(), new IsEqual<>(1)
        );
        fix.storage.reset();
        MatcherAssert.assertThat(
            "the sums", fix.ask(SUMS).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "one storage read for the sums", fix.storage.calls(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the upstream is not asked", fix.hosts.asked().size(), new IsEqual<>(asked)
        );
    }

    @Test
    void releasesHostNotAllowed502() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        fix.allowed = Set.of("github.com");
        for (final String path : List.of(
            "/" + DIR + ZIP, "/" + DIR + SUMS, "/" + DIR + KEYED, "/releases/terraform/index.json"
        )) {
            final ProviderPackageSliceTest.Answer res = fix.askPath(path);
            MatcherAssert.assertThat(path, res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
            MatcherAssert.assertThat(
                "why " + path, res.reason(), new IsEqual<>(Optional.of("download_host_not_allowed"))
            );
        }
        MatcherAssert.assertThat("nothing asked", fix.hosts.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void listingShowsCache() throws Exception {
        final Fixture fix = this.fixture();
        fix.put(DIR + SUMS, "sums");
        fix.put("releases/consul/1.17.0/consul_1.17.0_SHA256SUMS", "sums");
        final ProviderPackageSliceTest.Answer res = fix.askPath("/releases/terraform/");
        MatcherAssert.assertThat("listed", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "plain text",
            res.response().headers().values("Content-Type").get(0),
            new StringStartsWith("text/plain")
        );
        MatcherAssert.assertThat(
            "the cached release", res.text(), new StringContains(DIR + SUMS)
        );
        MatcherAssert.assertThat(
            "only what is under the path", res.text().contains("consul"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the whole tree",
            fix.askPath("/releases/").text(), new StringContains("releases/consul/1.17.0")
        );
        MatcherAssert.assertThat(
            "a browser's listing is left to the browse page",
            fix.askPath(
                RqMethod.GET, "/releases/terraform/", new Headers().add("Accept", "text/html")
            ).status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat("upstream never asked", fix.hosts.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void listingHidesTheSumsTheCacheWriterKeeps() throws Exception {
        final Fixture fix = this.fixture();
        fix.put(DIR + ZIP, "zip");
        fix.put(DIR + ZIP + ".sha256", "abc");
        fix.put(DIR + SUMS, "sums");
        fix.put("releases/consul/1.17.0/consul_1.17.0_linux_amd64.ZIP.SHA256", "abc");
        for (final String path : List.of("/releases/terraform/", "/releases/", "/" + DIR)) {
            final String text = fix.askPath(path).text();
            MatcherAssert.assertThat(
                "the files are listed under " + path, text, new StringContains(DIR + ZIP)
            );
            MatcherAssert.assertThat(
                "the sums are listed under " + path, text, new StringContains(DIR + SUMS)
            );
            MatcherAssert.assertThat(
                "the sidecars, which answer 404, are not under " + path,
                text.toLowerCase(java.util.Locale.ROOT).contains(".sha256"),
                new IsEqual<>(false)
            );
        }
        MatcherAssert.assertThat(
            "and they do answer 404",
            fix.ask(ZIP + ".sha256").status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @Test
    void indexJsonCachedAndRefreshedWhenStale() throws Exception {
        final Fixture fix = this.fixture();
        final Tick clock = new Tick();
        final Slice slice = fix.direct(clock, Duration.ofHours(2));
        final String path = "/releases/terraform/index.json";
        final String url = "https://releases.hashicorp.com/terraform/index.json";
        fix.index.set("{\"v\":1}");
        MatcherAssert.assertThat(
            "a miss is fetched", fix.askPath(slice, path).text(), new IsEqual<>("{\"v\":1}")
        );
        fix.awaitStored("releases/terraform/index.json", "{\"v\":1}");
        fix.index.set("{\"v\":2}");
        MatcherAssert.assertThat(
            "a fresh copy is served", fix.askPath(slice, path).text(), new IsEqual<>("{\"v\":1}")
        );
        Thread.sleep(200L);
        MatcherAssert.assertThat(
            "and the upstream is not asked", fix.hosts.count(url), new IsEqual<>(1L)
        );
        final CompletableFuture<Void> gate = new CompletableFuture<>();
        fix.hold.set(gate);
        clock.advance(Duration.ofHours(3));
        MatcherAssert.assertThat(
            "a stale copy is served while the upstream is held back",
            fix.askPath(slice, path).text(), new IsEqual<>("{\"v\":1}")
        );
        Fixture.await(() -> fix.hosts.count(url) == 2L);
        MatcherAssert.assertThat(
            "the refresh reached the upstream", fix.hosts.count(url), new IsEqual<>(2L)
        );
        MatcherAssert.assertThat(
            "and nothing was stored while it waited",
            fix.storedKey("releases/terraform/index.json"), new IsEqual<>(Optional.of("{\"v\":1}"))
        );
        gate.complete(null);
        fix.awaitStored("releases/terraform/index.json", "{\"v\":2}");
        MatcherAssert.assertThat(
            "and exactly one refresh was made", fix.hosts.count(url), new IsEqual<>(2L)
        );
        MatcherAssert.assertThat(
            "no cooldown on metadata", fix.cooldown.evaluated(), new IsEqual<>(List.of())
        );
    }

    @ParameterizedTest
    @CsvSource({
        "/releases/index.json,https://releases.hashicorp.com/index.json",
        "/releases/terraform/index.json,https://releases.hashicorp.com/terraform/index.json",
        "/releases/terraform/1.6.6/index.json,https://releases.hashicorp.com/terraform/1.6.6/index.json"
    })
    void indexJsonAtEveryLevel(final String path, final String url) throws Exception {
        final Fixture fix = this.fixture();
        fix.cooldown.breakDown();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(1)));
        final ProviderPackageSliceTest.Answer res = fix.askPath(path);
        MatcherAssert.assertThat(
            "served without a key or cooldown", res.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat("from the upstream", fix.hosts.count(url), new IsEqual<>(1L));
        fix.awaitStored(path.substring(1), fix.index.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/releases/Terraform/1.6.6/terraform_1.6.6_linux_amd64.zip",
        "/releases/terra_form/1.6.6/terra_form_1.6.6_linux_amd64.zip",
        "/releases/-terraform/1.6.6/x.zip",
        "/releases/terraform/1.6.6/linux/terraform_1.6.6_linux_amd64.zip",
        "/releases/terraform/1.6.6",
        "/releases/terraform",
        "/releases/terraform/1..6/terraform_1..6_linux_amd64.zip",
        "/releases/terraform/1.6.6/.terraform.zip",
        "/releases/terraform/1.6.6/terraform%201.zip",
        "/releases/a/b/c/index.json"
    })
    void invalidPathsAre404(final String path) throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        final ProviderPackageSliceTest.Answer res = fix.askPath(path);
        MatcherAssert.assertThat(path, res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
        MatcherAssert.assertThat("nothing asked", fix.hosts.asked(), new IsEqual<>(List.of()));
    }

    @Test
    void replayStoresNothing() throws Exception {
        final Fixture fix = this.fixture();
        fix.preseed();
        for (final String path : List.of(
            "/" + DIR + ZIP, "/" + DIR + SUMS, "/" + DIR + SIG, "/" + DIR + KEYED,
            "/releases/terraform/index.json"
        )) {
            MatcherAssert.assertThat(
                path,
                fix.askPath(RqMethod.GET, path, Fixture.replay()).status(),
                new IsEqual<>(RsStatus.OK)
            );
        }
        Thread.sleep(200L);
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
        MatcherAssert.assertThat("the keyring as it was", fix.keyring.all().size(), new IsEqual<>(1));
    }

    private Fixture fixture() {
        return new Fixture(new FileStorage(this.dir));
    }

    /**
     * Another fixture over the storage of one, as a node that restarted sees
     * it.
     *
     * @param fix Fixture
     * @return Fixture
     */
    private Fixture fixture(final Fixture fix) {
        final Fixture res = new Fixture(fix.storage.origin());
        res.released = fix.released;
        res.preseed();
        return res;
    }

    private Fixture fixture(final Storage storage) {
        return new Fixture(storage);
    }

    /**
     * A forged package of 3000 bytes in three chunks, ending with the empty
     * chunk the Jetty client sends at the end of every body.
     *
     * @return Answer of releases.hashicorp.com
     */
    private static Response forged() {
        return ResponseBuilder.ok().body(
            new Content.From(
                Optional.of(3000L),
                Flowable.fromArray(
                    ByteBuffer.wrap(new byte[1000]), ByteBuffer.wrap(new byte[1000]),
                    ByteBuffer.wrap(new byte[1000]), ByteBuffer.allocate(0)
                )
            )
        ).build();
    }

    /**
     * A clock a test moves.
     *
     * @since 2.2.21
     */
    static final class Tick extends Clock {

        /**
         * Now.
         */
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

        void advance(final Duration by) {
            this.now.updateAndGet(val -> val.plus(by));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now.get();
        }
    }

    /**
     * releases.hashicorp.com, a keyring, a cooldown and a storage, each set up
     * for one test.
     *
     * @since 2.2.21
     */
    static final class Fixture {

        /**
         * Hosts.
         */
        final FakeHosts hosts = new FakeHosts();

        /**
         * Keyring.
         */
        final WatchedKeyring keyring = new WatchedKeyring();

        /**
         * Storage.
         */
        final ProviderPackageSliceTest.CountingStorage storage;

        /**
         * Cooldown.
         */
        final ProviderDownloadSliceTest.Cool cooldown = new ProviderDownloadSliceTest.Cool();

        /**
         * Events queued.
         */
        final Queue<ArtifactEvent> events = new ConcurrentLinkedQueue<>();

        /**
         * The index.json releases.hashicorp.com serves at every level.
         */
        final AtomicReference<String> index = new AtomicReference<>("{\"name\":\"terraform\"}");

        /**
         * While set, the answer to an index.json is held back until it completes.
         */
        final AtomicReference<CompletableFuture<Void>> hold = new AtomicReference<>();

        /**
         * Last-Modified of the sums.
         */
        Optional<Instant> released = Optional.of(NOW.minus(Duration.ofDays(30)));

        /**
         * Hosts the repository allows.
         */
        Set<String> allowed = Set.of("releases.hashicorp.com");

        /**
         * The repository's registry.
         */
        URI registry = URI.create("https://registry.example.com");

        /**
         * Cooldown window in force.
         */
        Duration window = Duration.ofDays(7);

        /**
         * What releases.hashicorp.com answers for a path, before anything
         * else.
         */
        final Map<String, Supplier<Response>> paths = new ConcurrentHashMap<>();

        /**
         * Key that signs the sums; none means no signature is published.
         */
        TestPgpKeys signer = ReleasesSliceTest.hashicorp;

        /**
         * Whether the signature without a key id in its name is published.
         */
        boolean plain = true;

        /**
         * Whether the signature is made over other bytes than the sums.
         */
        boolean forgedSignature;

        /**
         * Sums the publisher signed, by file name.
         */
        private final Map<String, String> signed = new TreeMap<>();

        /**
         * What releases.hashicorp.com answers for a file of the release.
         */
        private final Map<String, Supplier<Response>> answers = new ConcurrentHashMap<>();

        /**
         * The slice, built on first use and kept, as the repository keeps it.
         */
        private Slice built;

        Fixture(final Storage origin) {
            this.storage = new ProviderPackageSliceTest.CountingStorage(origin);
            this.file(ZIP);
            this.file(MAC_ZIP);
            this.file(DEB);
            this.hosts.serve("releases.hashicorp.com", this::releases);
        }

        /**
         * HashiCorp's key, pre-seeded by an admin.
         */
        void preseed() {
            this.keyring.add(SCOPE, ReleasesSliceTest.hashicorp.armored(), "HashiCorp", "admin");
        }

        /**
         * A file the publisher listed, served as it was listed.
         *
         * @param name File name
         */
        void file(final String name) {
            this.signed.put(name, ProviderPackageSliceTest.Fixture.sha(Fixture.content(name)));
            this.answers.put(name, () -> ResponseBuilder.ok().body(Fixture.bytes(name)).build());
        }

        /**
         * A file releases.hashicorp.com serves but the sums do not list.
         *
         * @param name File name
         */
        void unlisted(final String name) {
            this.answers.put(name, () -> ResponseBuilder.ok().body(Fixture.bytes(name)).build());
        }

        /**
         * What releases.hashicorp.com answers for a file, whatever was listed.
         *
         * @param name File name
         * @param answer Answer
         */
        void answer(final String name, final Supplier<Response> answer) {
            this.answers.put(name, answer);
        }

        /**
         * Store a file as an earlier request would have.
         *
         * @param key Key
         * @param text Content
         */
        void put(final String key, final String text) {
            this.storage.origin().save(
                new Key.From(key), new Content.From(text.getBytes(StandardCharsets.UTF_8))
            ).join();
        }

        /**
         * The sums file as the publisher wrote it.
         *
         * @return Text
         */
        String sums() {
            final StringBuilder out = new StringBuilder();
            this.signed.forEach(
                (name, sum) -> out.append(sum).append("  ").append(name).append('\n')
            );
            return out.toString();
        }

        ProviderPackageSliceTest.Answer ask(final String file) throws Exception {
            return this.askPath("/" + DIR + file);
        }

        ProviderPackageSliceTest.Answer askPath(final String path) throws Exception {
            return this.askPath(RqMethod.GET, path, Headers.EMPTY);
        }

        ProviderPackageSliceTest.Answer askPath(final Slice slice, final String path)
            throws Exception {
            return Fixture.asked(slice, RqMethod.GET, path, Headers.EMPTY);
        }

        ProviderPackageSliceTest.Answer askPath(
            final RqMethod method, final String path, final Headers extra
        ) throws Exception {
            return Fixture.asked(this.slice(), method, path, extra);
        }

        Response response(final RqMethod method, final String path, final Headers headers)
            throws Exception {
            return this.slice().response(
                new RequestLine(method, path), headers, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        }

        Optional<String> stored(final String file) {
            return this.storedKey(DIR + file);
        }

        Optional<String> storedKey(final String name) {
            final Key key = new Key.From(name);
            final Optional<String> res;
            if (this.storage.origin().exists(key).join()) {
                res = Optional.of(
                    new String(
                        this.storage.origin().value(key).join().asBytes(),
                        StandardCharsets.UTF_8
                    )
                );
            } else {
                res = Optional.empty();
            }
            return res;
        }

        List<String> storedKeys() {
            final List<String> res = new ArrayList<>(0);
            for (final Key key : this.storage.origin().list(Key.ROOT).join()) {
                res.add(key.string());
            }
            return res;
        }

        /**
         * Wait until the commit of a file is over: the file is stored, then
         * the sum beside it, which the commit saves last ({@link FirstCommit}
         * holds the sum back until the file is in). A test that went on once
         * the file was in raced that last save.
         *
         * @param file File name
         * @throws InterruptedException When interrupted
         */
        void awaitStored(final String file) throws InterruptedException {
            final Key key = new Key.From(DIR + file);
            final Key sum = new Key.From(DIR + file + ".sha256");
            Fixture.await(
                () -> this.storage.origin().exists(key).join()
                    && this.storage.origin().exists(sum).join()
            );
            MatcherAssert.assertThat(
                "stored in time", this.storage.origin().exists(key).join(), new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "the sum beside it stored in time",
                this.storage.origin().exists(sum).join(), new IsEqual<>(true)
            );
        }

        void awaitStored(final String key, final String text) throws InterruptedException {
            Fixture.await(() -> this.storedKey(key).equals(Optional.of(text)));
            MatcherAssert.assertThat(
                "stored in time", this.storedKey(key), new IsEqual<>(Optional.of(text))
            );
        }

        ArtifactEvent awaitEvent() throws InterruptedException {
            Fixture.await(() -> !this.events.isEmpty());
            MatcherAssert.assertThat(
                "an event in time", this.events.isEmpty(), new IsEqual<>(false)
            );
            return this.events.peek();
        }

        Slice slice() {
            if (this.built == null) {
                final Duration span = this.window;
                this.built = new TerraformProxySlice(
                    this.hosts, this.registry, this.storage, "tf",
                    this.cooldown, this.keyring, new InMemoryShasumPins(), this.allowed,
                    Optional.of(this.events), () -> span
                );
            }
            return this.built;
        }

        /**
         * The releases alone behind the routes, with a clock and a metadata
         * period of the test.
         *
         * @param clock Clock
         * @param period Metadata period
         * @return Slice
         */
        Slice direct(final Clock clock, final Duration period) {
            return new TerraformProxySlice(
                new ReleasesSlice(
                    new DownloadHosts(
                        this.hosts, this.allowed, URI.create("https://registry.example.com")
                    ),
                    this.storage, new ProviderTrust(this.keyring), this.cooldown,
                    () -> Duration.ofDays(7), Optional.of(this.events), "tf",
                    Duration.ofSeconds(30), () -> period, clock
                )
            );
        }

        static Headers replay() {
            return new Headers().add(RequestTrace.HEADER, "replay");
        }

        /**
         * Bytes of a small file of the release.
         *
         * @param name File name
         * @return Content
         */
        static String content(final String name) {
            return "PK file of " + name;
        }

        static byte[] bytes(final String name) {
            return Fixture.content(name).getBytes(StandardCharsets.US_ASCII);
        }

        private static ProviderPackageSliceTest.Answer asked(
            final Slice slice, final RqMethod method, final String path, final Headers extra
        ) throws Exception {
            final String slot = RequestReasons.instance().open();
            final Headers headers = new Headers().add(RequestReasons.SLOT_HEADER, slot);
            headers.addAll(extra);
            final Response res = slice.response(
                new RequestLine(method, path), headers, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
            final byte[] body = res.body().asBytesFuture().get(30, TimeUnit.SECONDS);
            return new ProviderPackageSliceTest.Answer(res, body, RequestReasons.instance().close(slot));
        }

        private static void await(final BooleanSupplier done) throws InterruptedException {
            for (int tick = 0; tick < 500 && !done.getAsBoolean(); ++tick) {
                Thread.sleep(20L);
            }
        }

        private CompletableFuture<Response> releases(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            final String dir = "/terraform/1.6.6/";
            final byte[] sums = this.sums().getBytes(StandardCharsets.US_ASCII);
            final Response res;
            if (this.paths.containsKey(path)) {
                res = this.paths.get(path).get();
            } else if (path.endsWith("/index.json")) {
                final CompletableFuture<Void> gate = this.hold.get();
                if (gate != null) {
                    return gate.thenApply(
                        none -> ResponseBuilder.ok().textBody(this.index.get()).build()
                    );
                }
                res = ResponseBuilder.ok().textBody(this.index.get()).build();
            } else if (path.equals(dir + SUMS)) {
                final ResponseBuilder ok = ResponseBuilder.ok().body(sums);
                this.released.ifPresent(when -> ok.header(new LastModified(when)));
                res = ok.build();
            } else if (this.signer != null
                && (path.equals(dir + SIG) && this.plain || path.equals(dir + KEYED))) {
                final byte[] signedBytes;
                if (this.forgedSignature) {
                    signedBytes = "other sums".getBytes(StandardCharsets.US_ASCII);
                } else {
                    signedBytes = sums;
                }
                res = ResponseBuilder.ok().body(this.signer.sign(signedBytes)).build();
            } else if (path.startsWith(dir)
                && this.answers.containsKey(path.substring(dir.length()))) {
                res = this.answers.get(path.substring(dir.length())).get();
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return CompletableFuture.completedFuture(res);
        }
    }
}
