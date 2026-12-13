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
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.headers.LastModified;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.json.Json;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ProviderDownloadSlice}.
 *
 * @since 2.2.21
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.AvoidDuplicateLiterals"})
final class ProviderDownloadSliceTest {

    /**
     * Now.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    /**
     * Cooldown window.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Client-facing base of the repository.
     */
    private static final String BASE = "https://pantera.example.com/tf";

    /**
     * Download answer path.
     */
    private static final String PATH = "/v1/providers/example/demo/1.0.0/download/linux/amd64";

    /**
     * Scope of the namespace.
     */
    private static final String SCOPE = "terraform:registry.example.com/example";

    /**
     * Package file name.
     */
    private static final String ZIP = "terraform-provider-demo_1.0.0_linux_amd64.zip";

    /**
     * Sum of the package.
     */
    private static final String ZIP_SUM =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    /**
     * Upstream directory of the version.
     */
    private static final String FILES = "https://releases.example.com/demo/1.0.0/";

    /**
     * Name of the sums file.
     */
    private static final String SUMS_NAME = "terraform-provider-demo_1.0.0_SHA256SUMS";

    /**
     * Storage key of the sums.
     */
    private static final Key SUMS_KEY =
        new Key.From("providers/example/demo/1.0.0/" + ProviderDownloadSliceTest.SUMS_NAME);

    /**
     * Storage key of the signature.
     */
    private static final Key SIG_KEY = new Key.From(
        "providers/example/demo/1.0.0/" + ProviderDownloadSliceTest.SUMS_NAME + ".sig"
    );

    /**
     * Sums of the version.
     */
    private static final byte[] SUMS = (
        ProviderDownloadSliceTest.ZIP_SUM + "  " + ProviderDownloadSliceTest.ZIP + "\n"
            + "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
            + "  terraform-provider-demo_1.0.0_darwin_arm64.zip\n"
    ).getBytes(StandardCharsets.US_ASCII);

    /**
     * Key the publisher signs with.
     */
    private static TestPgpKeys first;

    /**
     * Another key.
     */
    private static TestPgpKeys second;

    @BeforeAll
    static void keys() {
        ProviderDownloadSliceTest.first = TestPgpKeys.generate("first@example.com");
        ProviderDownloadSliceTest.second = TestPgpKeys.generate("second@example.com");
    }

    @Test
    void firstUsePinsAndAnswersRewrittenUrls() throws Exception {
        final Fixture fix = new Fixture();
        final Answer res = fix.ask();
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        final JsonObject json = res.json();
        MatcherAssert.assertThat(
            "the package from this repository",
            json.getString("download_url"),
            new IsEqual<>(BASE + "/providers/example/demo/1.0.0/" + ZIP)
        );
        MatcherAssert.assertThat(
            "the sums from this repository",
            json.getString("shasums_url"),
            new IsEqual<>(BASE + "/" + SUMS_KEY.string())
        );
        MatcherAssert.assertThat(
            "the signature from this repository",
            json.getString("shasums_signature_url"),
            new IsEqual<>(BASE + "/" + SIG_KEY.string())
        );
        MatcherAssert.assertThat(
            "the registry's other fields are kept",
            json.getString("os") + json.getString("arch") + json.getString("filename")
                + json.getJsonArray("protocols").getString(0),
            new IsEqual<>("linuxamd64" + ZIP + "5.0")
        );
        MatcherAssert.assertThat(
            "the key is pinned",
            fix.keyring.trust(SCOPE, first.keyId()), new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "the sums are stored",
            fix.stored(SUMS_KEY), new IsEqual<>(Optional.of(new String(SUMS, StandardCharsets.US_ASCII)))
        );
        MatcherAssert.assertThat(
            "the signature is stored", fix.stored(SIG_KEY).isPresent(), new IsEqual<>(true)
        );
    }

    @Test
    void secondKeyPending403() throws Exception {
        final Fixture fix = new Fixture();
        fix.keyring.offer(SCOPE, first.armored(), "earlier");
        fix.signer = second;
        fix.offered = List.of(second);
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("untrusted_key")));
        MatcherAssert.assertThat(
            "the new key waits for an admin",
            fix.keyring.trust(SCOPE, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat("nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void unsignedRefusedThenAllowedAfterMark() throws Exception {
        final Fixture fix = new Fixture();
        fix.signer = null;
        fix.offered = List.of();
        final Answer refused = fix.ask();
        MatcherAssert.assertThat(
            "an unsigned package is refused", refused.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat("why", refused.reason(), new IsEqual<>(Optional.of("unsigned")));
        MatcherAssert.assertThat(
            "the scope waits for an admin",
            fix.keyring.mark(SCOPE), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
        fix.keyring.setMark(SCOPE, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin");
        final Answer allowed = fix.ask();
        MatcherAssert.assertThat("served", allowed.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "no key to check with",
            allowed.json().getJsonObject("signing_keys").getJsonArray("gpg_public_keys").size(),
            new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "no signature named",
            allowed.json().containsKey("shasums_signature_url"), new IsEqual<>(false)
        );
    }

    @Test
    void youngVersion403WithRetryAfter() throws Exception {
        final Fixture fix = new Fixture();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final Answer res = fix.ask();
        MatcherAssert.assertThat("blocked", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "Retry-After", res.response().headers().values("Retry-After").isEmpty(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "cooldown marker",
            res.response().headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("cooldown_active")));
        MatcherAssert.assertThat(
            "no key pinned for a blocked version", fix.keyring.all().isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat("nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void shasumsNewerThanRegistryDateDecides() throws Exception {
        final Fixture fix = new Fixture();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(30)));
        fix.modified = Optional.of(NOW.minus(Duration.ofDays(1)));
        final Answer res = fix.ask();
        MatcherAssert.assertThat("blocked", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "the newer date of the two is the release date",
            fix.cooldown.dates, new IsEqual<>(List.of(NOW.minus(Duration.ofDays(1))))
        );
        MatcherAssert.assertThat(
            "the cooldown artifact",
            fix.cooldown.artifacts, new IsEqual<>(List.of("example/demo 1.0.0"))
        );
    }

    @Test
    void undated403() throws Exception {
        final Fixture fix = new Fixture();
        fix.released = Optional.empty();
        fix.modified = Optional.empty();
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("undated")));
    }

    @Test
    void undatedServedWhenCooldownIsOff() throws Exception {
        final Fixture fix = new Fixture();
        fix.released = Optional.empty();
        fix.modified = Optional.empty();
        fix.window = Duration.ZERO;
        MatcherAssert.assertThat(
            "cooldown off cannot judge dates and does not ask for them",
            fix.ask().status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void hostNotAllowed502() throws Exception {
        final Fixture fix = new Fixture();
        fix.packageUrl = "https://evil.example.net/demo.zip";
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("download_host_not_allowed"))
        );
        MatcherAssert.assertThat(
            "no file is fetched",
            fix.hosts.asked().stream().anyMatch(url -> url.startsWith("https://releases.")),
            new IsEqual<>(false)
        );
    }

    @Test
    void redirectToForeignHost502() throws Exception {
        final Fixture fix = new Fixture();
        fix.redirect = Optional.of("https://evil.example.net/sums");
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("download_host_not_allowed"))
        );
        MatcherAssert.assertThat(
            "the foreign host is never asked",
            fix.hosts.asked().stream().anyMatch(url -> url.contains("evil.example.net")),
            new IsEqual<>(false)
        );
    }

    @Test
    void redirectToAllowedHostFollowed() throws Exception {
        final Fixture fix = new Fixture();
        fix.redirect = Optional.of("https://objects.example.com/sums?token=x");
        MatcherAssert.assertThat(fix.ask().status(), new IsEqual<>(RsStatus.OK));
    }

    @Test
    void oversizedShasums502() throws Exception {
        final Fixture fix = new Fixture();
        final byte[] big = new byte[ProviderShasums.MAX_SUMS + 1];
        Arrays.fill(big, (byte) 'a');
        fix.sums = big;
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat("nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void signingKeysAreOursNotRegistrys() throws Exception {
        final Fixture fix = new Fixture();
        fix.keyring.offer(SCOPE, first.armored(), "earlier");
        fix.offered = List.of(second, first);
        final Answer res = fix.ask();
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        final JsonObject key = res.json().getJsonObject("signing_keys")
            .getJsonArray("gpg_public_keys").getJsonObject(0);
        MatcherAssert.assertThat(
            "only our key",
            res.json().getJsonObject("signing_keys").getJsonArray("gpg_public_keys").size(),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "its id", key.getString("key_id"), new IsEqual<>(first.keyIdHex())
        );
        MatcherAssert.assertThat(
            "as we store it",
            key.getString("ascii_armor"),
            new IsEqual<>(fix.keyring.trustedKeys(SCOPE).get(0).armored())
        );
        MatcherAssert.assertThat(
            "the registry's other key is not stored",
            fix.keyring.trust(SCOPE, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
    }

    @Test
    void replayStoresNothing() throws Exception {
        final Fixture fix = new Fixture();
        final Answer res = fix.ask(new Headers().add(RequestTrace.HEADER, "t1"));
        MatcherAssert.assertThat("answered as for a client", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void registryShasumNotInSignedFile403() throws Exception {
        final Fixture fix = new Fixture();
        fix.shasum = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
        MatcherAssert.assertThat("nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void packageOfAnotherVersion403() throws Exception {
        final Fixture fix = new Fixture();
        final String old = "terraform-provider-demo_0.9.0_linux_amd64.zip";
        fix.filename = old;
        fix.sums = (ZIP_SUM + "  " + old + "\n").getBytes(StandardCharsets.US_ASCII);
        final Answer res = fix.ask();
        MatcherAssert.assertThat(
            "a signed file of another version is no answer for this one",
            res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
        MatcherAssert.assertThat(
            "no key pinned for it", fix.keyring.all().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void packageMissingFromSignedFile403() throws Exception {
        final Fixture fix = new Fixture();
        fix.sums = (
            ZIP_SUM + "  terraform-provider-demo_1.0.0_darwin_arm64.zip\n"
        ).getBytes(StandardCharsets.US_ASCII);
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
    }

    @Test
    void keyringUnavailable503() throws Exception {
        final Fixture fix = new Fixture();
        fix.keyring.breakDown();
        final Answer res = fix.ask();
        MatcherAssert.assertThat(
            "unavailable", res.status(), new IsEqual<>(RsStatus.SERVICE_UNAVAILABLE)
        );
        MatcherAssert.assertThat(
            "never untrusted_key", res.reason(), new IsEqual<>(Optional.of("keyring_unavailable"))
        );
    }

    @Test
    void cooldownFailureFailsClosed() throws Exception {
        final Fixture fix = new Fixture();
        fix.cooldown.broken = true;
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("cooldown_active")));
        MatcherAssert.assertThat("nothing stored", fix.storage.list(Key.ROOT).join().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void malformedShasums403() throws Exception {
        final Fixture fix = new Fixture();
        fix.sums = "this is not a sums file\n".getBytes(StandardCharsets.US_ASCII);
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("malformed")));
    }

    @Test
    void malformedSignature403() throws Exception {
        final Fixture fix = new Fixture();
        fix.signature = Optional.of("not a signature".getBytes(StandardCharsets.US_ASCII));
        final Answer res = fix.ask();
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("malformed")));
    }

    @Test
    void storedShasumsReverifiedWithoutRefetch() throws Exception {
        final Fixture fix = new Fixture();
        MatcherAssert.assertThat("first", fix.ask().status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("again", fix.ask().status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the sums are fetched once",
            fix.hosts.count(FILES + SUMS_NAME), new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "the signature is fetched once",
            fix.hosts.count(FILES + SUMS_NAME + ".sig"), new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "the stored copy is checked against cooldown again",
            fix.cooldown.dates.size(), new IsEqual<>(2)
        );
    }

    @Test
    void storedShasumsTamperedRefused() throws Exception {
        final Fixture fix = new Fixture();
        MatcherAssert.assertThat("first", fix.ask().status(), new IsEqual<>(RsStatus.OK));
        fix.storage.save(
            SUMS_KEY,
            new Content.From(
                ("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff  " + ZIP + "\n")
                    .getBytes(StandardCharsets.US_ASCII)
            )
        ).join();
        final Answer res = fix.ask();
        MatcherAssert.assertThat(
            "a stored copy is never trusted because it is stored",
            res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
    }

    @Test
    void storedShasumsRefusedOnceTheirKeyIsNoLongerTrusted() throws Exception {
        final Fixture fix = new Fixture();
        MatcherAssert.assertThat("first", fix.ask().status(), new IsEqual<>(RsStatus.OK));
        fix.keyring.add(SCOPE, second.armored(), null, "admin");
        fix.keyring.drop(SCOPE, first.keyIdHex(), "admin");
        final Answer res = fix.ask();
        MatcherAssert.assertThat(
            "the stored signature is checked against the keys trusted now",
            res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("untrusted_key")));
    }

    @Test
    void storedUndatedVersionAsksTheDateOfTheSums() throws Exception {
        final Fixture fix = new Fixture();
        MatcherAssert.assertThat("first", fix.ask().status(), new IsEqual<>(RsStatus.OK));
        fix.released = Optional.empty();
        MatcherAssert.assertThat(
            "the stored copy is dated by the upstream's Last-Modified",
            fix.ask().status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the stored sums are kept",
            fix.stored(SUMS_KEY),
            new IsEqual<>(Optional.of(new String(SUMS, StandardCharsets.US_ASCII)))
        );
    }

    @Test
    void invalidSegment404() throws Exception {
        final Fixture fix = new Fixture();
        final Answer res = fix.ask(
            "/v1/providers/ex.ample/demo/1.0.0/download/linux/amd64", new Headers()
        );
        MatcherAssert.assertThat("not found", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("nothing asked", fix.hosts.asked().isEmpty(), new IsEqual<>(true));
    }

    @Test
    void upstreamMissMapped() throws Exception {
        final Fixture fix = new Fixture();
        final Answer res = fix.ask(
            "/v1/providers/example/demo/9.9.9/download/linux/amd64", new Headers()
        );
        MatcherAssert.assertThat("not found", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the registry said so", res.reason(), new IsEqual<>(Optional.of("upstream_status_404"))
        );
    }

    /**
     * An answer with the reason noted for it.
     *
     * @param response Response
     * @param body Body
     * @param reason Reason noted
     */
    private record Answer(Response response, byte[] body, Optional<String> reason) {

        RsStatus status() {
            return this.response.status();
        }

        JsonObject json() {
            return Json.createReader(
                new StringReader(new String(this.body, StandardCharsets.UTF_8))
            ).readObject();
        }
    }

    /**
     * A registry, a download host, a keyring and a cooldown, each set up for
     * one test.
     *
     * @since 2.2.21
     */
    private static final class Fixture {

        /**
         * Hosts.
         */
        private final FakeHosts hosts = new FakeHosts();

        /**
         * Keyring.
         */
        private final WatchedKeyring keyring = new WatchedKeyring();

        /**
         * Storage.
         */
        private final InMemoryStorage storage = new InMemoryStorage();

        /**
         * Cooldown.
         */
        private final Cool cooldown = new Cool();

        /**
         * Cooldown window in force.
         */
        private Duration window = ProviderDownloadSliceTest.WINDOW;

        /**
         * Release date the registry gives.
         */
        private Optional<Instant> released = Optional.of(NOW.minus(Duration.ofDays(30)));

        /**
         * Last-Modified of the sums.
         */
        private Optional<Instant> modified = Optional.of(NOW.minus(Duration.ofDays(30)));

        /**
         * Key that signs the sums; null for none.
         */
        private TestPgpKeys signer = ProviderDownloadSliceTest.first;

        /**
         * Signature served in place of one made by {@link #signer}.
         */
        private Optional<byte[]> signature = Optional.empty();

        /**
         * Keys the registry offers.
         */
        private List<TestPgpKeys> offered = List.of(ProviderDownloadSliceTest.first);

        /**
         * Sums served.
         */
        private byte[] sums = SUMS;

        /**
         * Sum the registry names.
         */
        private String shasum = ZIP_SUM;

        /**
         * Package file name the registry names.
         */
        private String filename = ZIP;

        /**
         * Package URL the registry names.
         */
        private String packageUrl = FILES + ZIP;

        /**
         * Where the sums redirect to, if anywhere.
         */
        private Optional<String> redirect = Optional.empty();

        Fixture() {
            this.hosts.serve("registry.example.com", this::registry);
            this.hosts.serve("releases.example.com", this::files);
            this.hosts.serve("objects.example.com", (line, headers, body) -> this.sumsFile());
        }

        Answer ask() throws Exception {
            return this.ask(new Headers());
        }

        Answer ask(final Headers extra) throws Exception {
            return this.ask(PATH, extra);
        }

        Answer ask(final String path, final Headers extra) throws Exception {
            final String slot = RequestReasons.instance().open();
            final Headers headers = new Headers()
                .add(ClientBaseUrl.HEADER, BASE)
                .add(RequestReasons.SLOT_HEADER, slot);
            headers.addAll(extra);
            final Response res = this.slice().response(
                new RequestLine(RqMethod.GET, path), headers, Content.EMPTY
            ).get();
            final byte[] body = res.body().asBytesFuture().get();
            return new Answer(res, body, RequestReasons.instance().close(slot));
        }

        Optional<String> stored(final Key key) {
            final Optional<String> res;
            if (this.storage.exists(key).join()) {
                res = Optional.of(
                    new String(
                        this.storage.value(key).join().asBytes(), StandardCharsets.US_ASCII
                    )
                );
            } else {
                res = Optional.empty();
            }
            return res;
        }

        private ProviderDownloadSlice slice() {
            final URI registry = URI.create("https://registry.example.com");
            final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
            return new ProviderDownloadSlice(
                new ProviderShasums(
                    new RegistryClient(this.hosts.https("registry.example.com"), clock, registry),
                    new DownloadHosts(
                        this.hosts, Set.of("releases.example.com", "objects.example.com"), registry
                    ),
                    this.storage,
                    new ProviderTrust(this.keyring),
                    this.cooldown,
                    () -> this.window,
                    "tf",
                    "registry.example.com",
                    clock,
                    Runnable::run
                ),
                "tf"
            );
        }

        private CompletableFuture<Response> registry(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            final Response res;
            if ("/v1/providers/example/demo/versions".equals(path)) {
                final JsonObjectBuilder ver = Json.createObjectBuilder()
                    .add("version", "1.0.0")
                    .add("protocols", Json.createArrayBuilder().add("5.0"));
                this.released.ifPresent(when -> ver.add("discovered", when.toString()));
                res = ResponseBuilder.ok().jsonBody(
                    Json.createObjectBuilder()
                        .add("versions", Json.createArrayBuilder().add(ver)).build()
                ).build();
            } else if (PATH.equals(path)) {
                res = ResponseBuilder.ok().jsonBody(this.download()).build();
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return CompletableFuture.completedFuture(res);
        }

        private JsonObject download() {
            final JsonArrayBuilder keys = Json.createArrayBuilder();
            for (final TestPgpKeys key : this.offered) {
                keys.add(
                    Json.createObjectBuilder()
                        .add("key_id", key.keyIdHex())
                        .add("ascii_armor", new String(key.armored(), StandardCharsets.US_ASCII))
                );
            }
            final JsonObjectBuilder res = Json.createObjectBuilder()
                .add("protocols", Json.createArrayBuilder().add("5.0"))
                .add("os", "linux")
                .add("arch", "amd64")
                .add("filename", this.filename)
                .add("download_url", this.packageUrl)
                .add("shasums_url", FILES + SUMS_NAME)
                .add("shasum", this.shasum)
                .add(
                    "signing_keys",
                    Json.createObjectBuilder().add("gpg_public_keys", keys)
                );
            if (this.signer != null || this.signature.isPresent()) {
                res.add("shasums_signature_url", FILES + SUMS_NAME + ".sig");
            }
            return res.build();
        }

        private CompletableFuture<Response> files(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            final CompletableFuture<Response> res;
            if (path.endsWith(SUMS_NAME) && this.redirect.isPresent()) {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.from(RsStatus.MOVED_TEMPORARILY)
                        .header("Location", this.redirect.get()).build()
                );
            } else if (path.endsWith(SUMS_NAME)) {
                res = this.sumsFile();
            } else if (path.endsWith(SUMS_NAME + ".sig")) {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body(
                        this.signature.orElseGet(() -> this.signer.sign(this.sums))
                    ).build()
                );
            } else {
                res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            }
            return res;
        }

        private CompletableFuture<Response> sumsFile() {
            final ResponseBuilder res = ResponseBuilder.ok().body(this.sums);
            this.modified.ifPresent(when -> res.header(new LastModified(when)));
            return CompletableFuture.completedFuture(res.build());
        }
    }

    /**
     * Cooldown that blocks what was released inside the window, from the
     * date its inspector gives.
     *
     * @since 2.2.21
     */
    private static final class Cool implements CooldownService {

        /**
         * Dates evaluated.
         */
        private final List<Instant> dates = new CopyOnWriteArrayList<>();

        /**
         * Artifacts evaluated, {@code <artifact> <version>}.
         */
        private final List<String> artifacts = new CopyOnWriteArrayList<>();

        /**
         * Whether evaluations fail.
         */
        private volatile boolean broken;

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            if (this.broken) {
                return CompletableFuture.failedFuture(new IllegalStateException("cooldown down"));
            }
            return inspector.releaseDate(request.artifact(), request.version()).thenApply(
                date -> {
                    this.artifacts.add(request.artifact() + " " + request.version());
                    date.ifPresent(this.dates::add);
                    final CooldownResult res;
                    if (date.isPresent() && date.get().plus(WINDOW).isAfter(NOW)) {
                        res = CooldownResult.blocked(
                            new CooldownBlock(
                                request.repoType(), request.repoName(), request.artifact(),
                                request.version(), CooldownReason.FRESH_RELEASE, NOW,
                                date.get().plus(WINDOW), List.of()
                            )
                        );
                    } else {
                        res = CooldownResult.allowed();
                    }
                    return res;
                }
            );
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact, final String version,
            final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
