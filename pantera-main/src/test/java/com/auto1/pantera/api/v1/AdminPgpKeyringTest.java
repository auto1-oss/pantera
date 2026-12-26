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
package com.auto1.pantera.api.v1;

import com.auto1.pantera.api.AuthTokenRest;
import com.auto1.pantera.asto.misc.Cleanable;
import com.auto1.pantera.audit.AuditEvent;
import com.auto1.pantera.audit.AuditService;
import com.auto1.pantera.audit.AuditServiceRegistry;
import com.auto1.pantera.cache.CacheBroadcast;
import com.auto1.pantera.security.pgp.InMemoryScopedKeyring;
import com.auto1.pantera.security.pgp.PgpVerifier;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.ScopedKeyringContract;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.test.InMemoryAuthSettings;
import com.auto1.pantera.test.InMemoryCacheBroadcast;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.PermissionCollection;
import java.security.Permissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyPacket;
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * HTTP contract of the PGP keyring admin routes ({@code /api/v1/admin/pgp-keys},
 * {@code /api/v1/admin/pgp-scopes}) against the real {@link AdminAuthHandler}
 * over an in-memory keyring: no database, no Docker.
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class AdminPgpKeyringTest {

    /**
     * Keys endpoint.
     */
    private static final String KEYS = "/api/v1/admin/pgp-keys";

    /**
     * Scopes endpoint.
     */
    private static final String SCOPES = "/api/v1/admin/pgp-scopes";

    /**
     * A Terraform scope.
     */
    private static final String SCOPE = "terraform:registry.example.com/hashicorp";

    /**
     * The same scope, spelled otherwise.
     */
    private static final String SPELLED = "Terraform:Registry.Example.com/HashiCorp";

    /**
     * Another Terraform scope.
     */
    private static final String OTHER = "terraform:registry.example.com/other";

    /**
     * What asked for a key on first use.
     */
    private static final String ASKED = "registry.example.com/hashicorp/aws 5.0.0";

    /**
     * A key whose primary key signs.
     */
    private static TestPgpKeys first;

    /**
     * Another key whose primary key signs.
     */
    private static TestPgpKeys second;

    /**
     * A key whose primary key is revoked.
     */
    private static TestPgpKeys withdrawn;

    /**
     * A key with no key that may sign.
     */
    private static TestPgpKeys signless;

    /**
     * Keyring under test.
     */
    private ScopedKeyring keyring;

    /**
     * Audit events recorded.
     */
    private final List<AuditEvent> audit = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void keys() {
        AdminPgpKeyringTest.first = TestPgpKeys.generate("first@example.com");
        AdminPgpKeyringTest.second = TestPgpKeys.generate("second@example.com");
        AdminPgpKeyringTest.withdrawn = TestPgpKeys.withRevokedPrimary("withdrawn@example.com");
        AdminPgpKeyringTest.signless = TestPgpKeys.withoutSigningKey("signless@example.com");
    }

    @BeforeEach
    void setUp() {
        this.keyring = new InMemoryScopedKeyring();
        AuditServiceRegistry.instance().setSharedService(
            (AuditService) event -> {
                this.audit.add(event);
                return CompletableFuture.completedFuture(null);
            }
        );
    }

    @AfterEach
    void tearDown() {
        AuditServiceRegistry.instance().clear();
    }

    @Test
    void listFiltersByScope(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.add(AdminPgpKeyringTest.OTHER, second.armored(), "release key", "root");
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.GET,
            AdminPgpKeyringTest.KEYS + "?scope=" + AdminPgpKeyringTest.query(AdminPgpKeyringTest.SPELLED),
            null
        );
        MatcherAssert.assertThat("GET answers 200", res.statusCode(), new IsEqual<>(200));
        final JsonArray keys = res.bodyAsJsonObject().getJsonArray("keys");
        MatcherAssert.assertThat(
            "the keys of the scope, under any spelling of it",
            AdminPgpKeyringTest.ids(keys),
            new IsEqual<>(
                List.of(first.keyIdHex(), second.keyIdHex()).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
        final JsonObject pinned = AdminPgpKeyringTest.find(keys, first.keyIdHex());
        MatcherAssert.assertThat(
            "a key names its scope", pinned.getString("scope"),
            new IsEqual<>(AdminPgpKeyringTest.SCOPE)
        );
        MatcherAssert.assertThat(
            "its state", pinned.getString("state"), new IsEqual<>("trusted")
        );
        MatcherAssert.assertThat(
            "its fingerprint", pinned.getString("fingerprint").matches("[0-9A-F]{40}"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "what asked for it", pinned.getString("requested_for"),
            new IsEqual<>(AdminPgpKeyringTest.ASKED)
        );
        MatcherAssert.assertThat(
            "who stored it", pinned.getString("uploaded_by"), new IsEqual<>("first-use")
        );
        MatcherAssert.assertThat(
            "when, as an ISO instant",
            pinned.getString("uploaded_at").endsWith("Z"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and its description, none for a pinned key",
            pinned.getValue("description"), new IsNull<>()
        );
        MatcherAssert.assertThat(
            "the other key waits",
            AdminPgpKeyringTest.find(keys, second.keyIdHex()).getString("state"),
            new IsEqual<>("pending")
        );
        MatcherAssert.assertThat(
            "the key material is never listed",
            pinned.fieldNames().stream().anyMatch(name -> name.contains("armored")),
            new IsEqual<>(false)
        );
        final JsonArray all = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.GET, AdminPgpKeyringTest.KEYS, null
        ).bodyAsJsonObject().getJsonArray("keys");
        MatcherAssert.assertThat(
            "without a scope, every key of every scope", all.size(), new IsEqual<>(3)
        );
        MatcherAssert.assertThat(
            "with its description",
            all.getJsonObject(2).getString("description"), new IsEqual<>("release key")
        );
    }

    @Test
    void addDefaultsToMaven(final Vertx vertx) throws Exception {
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject()
                .put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
                .put("description", "release key")
        );
        MatcherAssert.assertThat("POST answers 201", res.statusCode(), new IsEqual<>(201));
        final JsonObject added = res.bodyAsJsonObject().getJsonArray("keys").getJsonObject(0);
        MatcherAssert.assertThat(
            "a key without a scope goes to maven", added.getString("scope"),
            new IsEqual<>("maven")
        );
        MatcherAssert.assertThat(
            "under its primary key id", added.getString("key_id_hex"),
            new IsEqual<>(first.keyIdHex())
        );
        MatcherAssert.assertThat(
            "with its fingerprint", added.getString("fingerprint").matches("[0-9A-F]{40}"),
            new IsEqual<>(true)
        );
        final ScopedKeyring.ScopedKey stored = this.keyring.trustedKeys("maven").get(0);
        MatcherAssert.assertThat(
            "the key is trusted in maven", stored.keyIdHex(), new IsEqual<>(first.keyIdHex())
        );
        MatcherAssert.assertThat(
            "uploaded by the admin", stored.uploadedBy(), new IsEqual<>("alice")
        );
        MatcherAssert.assertThat(
            "with its description", stored.description(), new IsEqual<>("release key")
        );
    }

    @Test
    void addAnnouncesTheScopeToOtherNodes(final Vertx vertx) throws Exception {
        final InMemoryCacheBroadcast.Bus bus = new InMemoryCacheBroadcast.Bus();
        final InMemoryCacheBroadcast here = new InMemoryCacheBroadcast(bus);
        final InMemoryCacheBroadcast peer = new InMemoryCacheBroadcast(bus);
        final List<String> heard = new CopyOnWriteArrayList<>();
        peer.register(
            PgpKeyringSync.NAMESPACE,
            new Cleanable<>() {
                @Override
                public void invalidate(final String key) {
                    heard.add(key);
                }

                @Override
                public void invalidateAll() {
                    heard.add("*");
                }
            }
        );
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE, Optional.of(here)), HttpMethod.POST,
            AdminPgpKeyringTest.KEYS,
            new JsonObject().put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
        );
        MatcherAssert.assertThat("POST answers 201", res.statusCode(), new IsEqual<>(201));
        MatcherAssert.assertThat(
            "another node hears the changed scope", heard, new IsEqual<>(List.of("maven"))
        );
    }

    @Test
    void addUnusable409(final Vertx vertx) throws Exception {
        this.keyring.add(AdminPgpKeyringTest.SCOPE, first.armored(), "release key", "root");
        final List<ScopedKeyring.ScopedKey> before = this.keyring.all();
        final int port = this.serve(vertx, Policy.FREE);
        for (final TestPgpKeys key : List.of(withdrawn, signless, TestPgpKeys.withoutUserId())) {
            final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                    .put("public_key_armored", AdminPgpKeyringTest.text(key.armored()))
            );
            MatcherAssert.assertThat(
                "a key that verifies nothing is not added", res.statusCode(), new IsEqual<>(409)
            );
            MatcherAssert.assertThat(
                "the answer says why", res.bodyAsJsonObject().getString("error"),
                new IsEqual<>("pgp_key_unusable")
            );
            MatcherAssert.assertThat(
                "and that the key is not added",
                res.bodyAsJsonObject().getString("message"),
                new org.hamcrest.core.StringEndsWith("and is not added")
            );
        }
        MatcherAssert.assertThat(
            "nothing is stored beside the key the scope held",
            this.keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
    }

    /**
     * A copy of a key the scope trusts that carries a revocation (of its
     * only user id, of the key, or by a designated revoker the scope holds)
     * is joined with the stored copy: the stored key takes the revocation
     * and verifies nothing from then on, and the answer says so.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addRevokedCopyOfStoredKeyRevokesIt(final Vertx vertx) throws Exception {
        final TestPgpKeys user = TestPgpKeys.generate("user@example.com");
        final TestPgpKeys self = TestPgpKeys.generate("self@example.com");
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys named = TestPgpKeys.withRevoker("named@example.com", revoker);
        for (final TestPgpKeys key : List.of(user, self, revoker, named)) {
            this.keyring.add(AdminPgpKeyringTest.SCOPE, key.armored(), "release key", "root");
        }
        final int port = this.serve(vertx, Policy.FREE);
        final byte[] data = "SHA256SUMS".getBytes(StandardCharsets.US_ASCII);
        final List<List<TestPgpKeys>> copies = List.of(
            List.of(user, user.withUserIdRevoked()), List.of(self, self.revoked()),
            List.of(named, named.revokedBy(revoker))
        );
        for (final List<TestPgpKeys> pair : copies) {
            final TestPgpKeys stored = pair.get(0);
            MatcherAssert.assertThat(
                "the stored key verifies before",
                new PgpVerifier(this.keyring.trusted(AdminPgpKeyringTest.SCOPE))
                    .verify(data, stored.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                    .put("public_key_armored", AdminPgpKeyringTest.text(pair.get(1).armored()))
            );
            MatcherAssert.assertThat(
                "a revoked copy is no key to trust", res.statusCode(), new IsEqual<>(409)
            );
            MatcherAssert.assertThat(
                "the answer names the reason", res.bodyAsJsonObject().getString("error"),
                new IsEqual<>("pgp_key_unusable")
            );
            MatcherAssert.assertThat(
                "and says the stored key took the revocation",
                res.bodyAsJsonObject().getString("message"),
                new org.hamcrest.core.StringContains(
                    "The scope holds it: the stored copy took the signatures of this one,"
                        + " its revocations included, and verifies nothing"
                )
            );
            MatcherAssert.assertThat(
                "the stored key stays trusted",
                this.keyring.trustedKeys(AdminPgpKeyringTest.SCOPE).stream()
                    .anyMatch(row -> row.keyIdHex().equals(stored.keyIdHex())),
                new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "and verifies nothing any more",
                new PgpVerifier(this.keyring.trusted(AdminPgpKeyringTest.SCOPE))
                    .verify(data, stored.sign(data)),
                new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
            );
        }
        MatcherAssert.assertThat(
            "every change of a stored key is audited",
            this.audit.stream().map(AuditEvent::target).collect(Collectors.toList()),
            new IsEqual<>(List.of(user.keyIdHex(), self.keyIdHex(), named.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "as an add", this.audit.stream().map(AuditEvent::action).distinct()
                .collect(Collectors.toList()),
            new IsEqual<>(List.of("PGP_KEY_ADD"))
        );
    }

    /**
     * A revoked copy of a key stored per key and per subkey, as 2.2.20
     * operators added keys by hand: the old row of the subkey goes with the
     * join, so the subkey verifies nothing either, and the answer, the audit
     * and the log say so. A key held only in the old row of its subkey is
     * stored with the revocation, and the old row goes too.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addRevokedCopyDropsOldRowsOfTheKey(final Vertx vertx) throws Exception {
        final TestPgpKeys paired = TestPgpKeys.withSigningSubkey("paired@example.com");
        final TestPgpKeys lone = TestPgpKeys.withSigningSubkey("lone@example.com");
        final InMemoryScopedKeyring memory = (InMemoryScopedKeyring) this.keyring;
        ScopedKeyringContract.storeAsIs(
            memory, AdminPgpKeyringTest.handAdded(paired.keyIdHex(), paired.fingerprint(), paired)
        );
        for (final TestPgpKeys key : List.of(paired, lone)) {
            ScopedKeyringContract.storeAsIs(
                memory,
                AdminPgpKeyringTest.handAdded(
                    TestPgpKeys.hex(key.signingKeyId()), "0123456789ABCDEF0123456789ABCDEF01234567",
                    key
                )
            );
        }
        final int port = this.serve(vertx, Policy.FREE);
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        for (final TestPgpKeys key : List.of(paired, lone)) {
            final String sub = TestPgpKeys.hex(key.signingKeyId());
            MatcherAssert.assertThat(
                "the subkey verifies before",
                new PgpVerifier(this.keyring.trusted("maven")).verify(data, key.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", "maven")
                    .put("public_key_armored", AdminPgpKeyringTest.text(key.revoked().armored()))
            );
            MatcherAssert.assertThat(
                "a revoked copy answers 409", res.statusCode(), new IsEqual<>(409)
            );
            MatcherAssert.assertThat(
                "no row keeps trusting the subkey",
                new PgpVerifier(this.keyring.trusted("maven")).verify(data, key.sign(data)),
                new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
            );
            MatcherAssert.assertThat(
                "the answer names the old row dropped",
                res.bodyAsJsonObject().getString("message"),
                new org.hamcrest.core.StringEndsWith("The old rows of its keys are dropped: " + sub)
            );
            MatcherAssert.assertThat(
                "the audit lists the old row dropped",
                this.audit.get(this.audit.size() - 1).details().get("dropped"),
                new IsEqual<>(List.of(sub))
            );
        }
        MatcherAssert.assertThat(
            "each key is held under its own id only",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toList()),
            new IsEqual<>(
                List.of(paired.keyIdHex(), lone.keyIdHex()).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
    }

    /**
     * A copy that revokes the signing subkey of a key stored per key and per
     * subkey, as 2.2.20 operators added keys by hand, while its primary key
     * stays valid: the old row of the subkey goes with the join, so the
     * subkey verifies nothing, the primary key still does, and the answer
     * (201) and the audit name the old row dropped. A key held only in the
     * old row of its subkey is stored under its own id, and the old row goes.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addCopyRevokingASubkeyDropsItsOldRow(final Vertx vertx) throws Exception {
        final TestPgpKeys paired = TestPgpKeys.generate("paired@example.com").withNewSubkey();
        final TestPgpKeys lone = TestPgpKeys.generate("lone@example.com").withNewSubkey();
        final InMemoryScopedKeyring memory = (InMemoryScopedKeyring) this.keyring;
        ScopedKeyringContract.storeAsIs(
            memory, AdminPgpKeyringTest.handAdded(paired.keyIdHex(), paired.fingerprint(), paired)
        );
        for (final TestPgpKeys key : List.of(paired, lone)) {
            ScopedKeyringContract.storeAsIs(
                memory,
                AdminPgpKeyringTest.handAdded(
                    TestPgpKeys.hex(key.signingKeyId()), "0123456789ABCDEF0123456789ABCDEF01234567",
                    key
                )
            );
        }
        final int port = this.serve(vertx, Policy.FREE);
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        for (final TestPgpKeys key : List.of(paired, lone)) {
            final String sub = TestPgpKeys.hex(key.signingKeyId());
            MatcherAssert.assertThat(
                "the subkey verifies before",
                new PgpVerifier(this.keyring.trusted("maven")).verify(data, key.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", "maven").put(
                    "public_key_armored",
                    AdminPgpKeyringTest.text(key.withSubkeyRevoked().armored())
                )
            );
            MatcherAssert.assertThat(
                "no row keeps trusting the revoked subkey",
                new PgpVerifier(this.keyring.trusted("maven")).verify(data, key.sign(data)),
                new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
            );
            MatcherAssert.assertThat(
                "the primary key still verifies",
                new PgpVerifier(this.keyring.trusted("maven"))
                    .verify(data, key.signWithPrimary(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "a copy that may sign is added", res.statusCode(), new IsEqual<>(201)
            );
            MatcherAssert.assertThat(
                "the answer names the old row dropped",
                res.bodyAsJsonObject().getJsonArray("keys").getJsonObject(0)
                    .getJsonArray("dropped"),
                new IsEqual<>(new JsonArray().add(sub))
            );
            MatcherAssert.assertThat(
                "the audit lists the old row dropped",
                this.audit.get(this.audit.size() - 1).details().get("dropped"),
                new IsEqual<>(List.of(sub))
            );
        }
        MatcherAssert.assertThat(
            "each key is held under its own id only",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toList()),
            new IsEqual<>(
                List.of(paired.keyIdHex(), lone.keyIdHex()).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
    }

    /**
     * A revoked copy of a key the scope holds only in an old subkey row that
     * also holds the key of its designated revoker: dropping that row would
     * drop the revocation with it, and the key would verify. The add changes
     * nothing, answers 409 and names that old row as the row to drop first:
     * the key has no row under its own id, so dropping the key by its id
     * would find nothing. Dropping the row named answers 204, and then
     * neither the key nor its subkey verifies.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addRefusedWhenDroppingOldRowsWouldUnrevoke(final Vertx vertx) throws Exception {
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key =
            TestPgpKeys.withRevoker("revoked@example.com", revoker).withNewSubkey();
        final String sub = TestPgpKeys.hex(key.signingKeyId());
        ScopedKeyringContract.storeAsIs(
            (InMemoryScopedKeyring) this.keyring,
            new ScopedKeyring.ScopedKey(
                "maven", sub, "0123456789ABCDEF0123456789ABCDEF01234567",
                AdminPgpKeyringTest.text(TestPgpKeys.block(key, revoker)), "trusted", null,
                "admin", Instant.now(), null
            )
        );
        final List<ScopedKeyring.ScopedKey> before = this.keyring.all();
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", "maven").put(
                "public_key_armored", AdminPgpKeyringTest.text(key.revokedBy(revoker).armored())
            )
        );
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        final PgpVerifier verifier = new PgpVerifier(this.keyring.trusted("maven"));
        MatcherAssert.assertThat(
            "the primary key does not verify",
            verifier.verify(data, key.signWithPrimary(data)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat("nothing changed", this.keyring.all(), new IsEqual<>(before));
        MatcherAssert.assertThat("the add is refused", res.statusCode(), new IsEqual<>(409));
        MatcherAssert.assertThat(
            "the answer names the key and the old row to drop first",
            res.bodyAsJsonObject().getString("message"),
            new StringContains(
                "or by this copy: " + key.keyIdHex() + ". Nothing is changed. Drop their rows"
                    + " first, in this order: " + sub + "; that takes trust away. Key "
                    + key.keyIdHex() + " then verifies nothing. Do not add this copy again"
            )
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "the old row named is dropped",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE, AdminPgpKeyringTest.key(sub, "maven"), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "then neither the primary key nor the subkey verifies",
            List.of(
                verifier.verify(data, key.signWithPrimary(data)),
                verifier.verify(data, key.sign(data))
            ),
            new IsEqual<>(
                List.of(PgpVerifier.Result.UNTRUSTED_KEY, PgpVerifier.Result.UNTRUSTED_KEY)
            )
        );
    }

    /**
     * A drop never lets a revoked key verify again. Dropping a key takes its
     * old subkey row along; when that row holds the only copy in the scope
     * of another key's designated revoker, the other, revoked key would
     * verify again: the drop answers 409 {@code CONFLICT}, changes nothing,
     * audits nothing and names the other key's row to drop first. With that
     * row gone, the drop answers 204. A plain add and a plain drop in the
     * same scope answer 201 and 204 as before.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void dropRefusedWhenItWouldUnrevoke(final Vertx vertx) throws Exception {
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker);
        final TestPgpKeys key = TestPgpKeys.generate("key@example.com").withNewSubkey();
        final String sub = TestPgpKeys.hex(key.signingKeyId());
        this.keyring.add("maven", key.armored(), null, "admin");
        ScopedKeyringContract.storeAsIs(
            (InMemoryScopedKeyring) this.keyring,
            new ScopedKeyring.ScopedKey(
                "maven", sub, "0123456789ABCDEF0123456789ABCDEF01234567",
                AdminPgpKeyringTest.text(TestPgpKeys.block(key, revoker)), "trusted", null,
                "admin", Instant.now(), null
            )
        );
        this.keyring.add("maven", other.revokedBy(revoker).armored(), null, "admin");
        final int port = this.serve(vertx, Policy.FREE);
        MatcherAssert.assertThat(
            "a plain add answers 201",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", "maven")
                    .put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
            ).statusCode(),
            new IsEqual<>(201)
        );
        MatcherAssert.assertThat(
            "a plain drop answers 204",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(first.keyIdHex(), "maven"), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        final List<ScopedKeyring.ScopedKey> before = this.keyring.all();
        final int audited = this.audit.size();
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.DELETE, AdminPgpKeyringTest.key(key.keyIdHex(), "maven"), null
        );
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        final PgpVerifier verifier = new PgpVerifier(this.keyring.trusted("maven"));
        MatcherAssert.assertThat(
            "the other key stays revoked",
            verifier.verify(data, other.sign(data)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat("nothing changed", this.keyring.all(), new IsEqual<>(before));
        MatcherAssert.assertThat("the drop is refused", res.statusCode(), new IsEqual<>(409));
        MatcherAssert.assertThat(
            "as a delete that something depends on",
            res.bodyAsJsonObject().getString("error"), new IsEqual<>("CONFLICT")
        );
        MatcherAssert.assertThat(
            "the answer names the revoked key and its row to drop first",
            res.bodyAsJsonObject().getString("message"),
            new StringContains(
                "revoked now: " + other.keyIdHex() + ". Nothing is changed. Drop their rows"
                    + " first, in this order: " + other.keyIdHex() + "; that takes trust away,"
                    + " and key " + key.keyIdHex() + " can then be dropped"
            )
        );
        MatcherAssert.assertThat(
            "nothing is audited", this.audit.size(), new IsEqual<>(audited)
        );
        MatcherAssert.assertThat(
            "the row named is dropped",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(other.keyIdHex(), "maven"), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "then the key is dropped",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(key.keyIdHex(), "maven"), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "and nothing verifies again",
            List.of(
                verifier.verify(data, other.sign(data)), verifier.verify(data, key.sign(data)),
                verifier.verify(data, key.signWithPrimary(data))
            ),
            new IsEqual<>(
                List.of(
                    PgpVerifier.Result.UNTRUSTED_KEY, PgpVerifier.Result.UNTRUSTED_KEY,
                    PgpVerifier.Result.UNTRUSTED_KEY
                )
            )
        );
    }

    /**
     * Adding a key again over its own row, when that row holds a whole block
     * with the key of a designated revoker, keeps the key alone, so the
     * revoker's key would leave the scope. A plain copy would let another
     * key the revoker revoked verify again; a copy the revoker revoked would
     * let the key itself verify. Each add answers 409 and changes nothing;
     * never 201 with the key verifying. The second names both keys, and
     * their rows in the order they can be dropped: the other key's first,
     * as dropping the key's row first would let the other key verify.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addRefusedWhenTheJoinWouldUnrevoke(final Vertx vertx) throws Exception {
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("key@example.com", revoker);
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker);
        ScopedKeyringContract.storeAsIs(
            (InMemoryScopedKeyring) this.keyring,
            new ScopedKeyring.ScopedKey(
                "maven", key.keyIdHex(), key.fingerprint(),
                AdminPgpKeyringTest.text(TestPgpKeys.block(key, revoker)), "trusted", null,
                "admin", Instant.now(), null
            )
        );
        this.keyring.add("maven", other.revokedBy(revoker).armored(), null, "admin");
        final List<ScopedKeyring.ScopedKey> before = this.keyring.all();
        final int port = this.serve(vertx, Policy.FREE);
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        final PgpVerifier verifier = new PgpVerifier(this.keyring.trusted("maven"));
        final HttpResponse<Buffer> plain = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", "maven")
                .put("public_key_armored", AdminPgpKeyringTest.text(key.armored()))
        );
        MatcherAssert.assertThat(
            "the other key stays revoked", verifier.verify(data, other.sign(data)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "a plain copy is refused",
            List.of(plain.statusCode(), plain.bodyAsJsonObject().getString("error")),
            new IsEqual<>(List.of(409, "pgp_key_unusable"))
        );
        MatcherAssert.assertThat(
            "naming the other key and its row",
            plain.bodyAsJsonObject().getString("message"),
            new StringContains(
                "or by this copy: " + other.keyIdHex() + ". Nothing is changed. Drop their rows"
                    + " first, in this order: " + other.keyIdHex() + "; that takes trust away,"
                    + " and the copy can then be added"
            )
        );
        final HttpResponse<Buffer> revoked = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", "maven").put(
                "public_key_armored", AdminPgpKeyringTest.text(key.revokedBy(revoker).armored())
            )
        );
        MatcherAssert.assertThat(
            "the key verifies no more than before", verifier.verify(data, key.sign(data)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "a revoked copy is refused, not trusted",
            List.of(revoked.statusCode(), revoked.bodyAsJsonObject().getString("error")),
            new IsEqual<>(List.of(409, "pgp_key_unusable"))
        );
        MatcherAssert.assertThat(
            "naming both keys, and their rows, the other key's first",
            revoked.bodyAsJsonObject().getString("message"),
            new StringContains(
                "or by this copy: "
                    + List.of(key.keyIdHex(), other.keyIdHex()).stream().sorted()
                        .collect(Collectors.joining(", "))
                    + ". Nothing is changed. Drop their rows first, in this order: "
                    + other.keyIdHex() + ", " + key.keyIdHex() + "; that takes trust away. Key "
                    + key.keyIdHex() + " then verifies nothing. Do not add this copy again"
            )
        );
        MatcherAssert.assertThat("nothing changed", this.keyring.all(), new IsEqual<>(before));
        MatcherAssert.assertThat(
            "the rows named are dropped in that order",
            List.of(
                AdminPgpKeyringTest.call(
                    vertx, port, HttpMethod.DELETE,
                    AdminPgpKeyringTest.key(other.keyIdHex(), "maven"), null
                ).statusCode(),
                AdminPgpKeyringTest.call(
                    vertx, port, HttpMethod.DELETE,
                    AdminPgpKeyringTest.key(key.keyIdHex(), "maven"), null
                ).statusCode()
            ),
            new IsEqual<>(List.of(204, 204))
        );
    }

    /**
     * A key that binds another key's public signing subkey without its
     * back-signature does not hold the other key's old row under that
     * subkey's id: a revoked copy of it the scope does not hold is not
     * added, a revoked copy of it the scope holds verifies nothing, and
     * the other key's row stays and its subkey still verifies.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addOfAKeyBindingAForeignSubkeyLeavesItsOldRow(final Vertx vertx) throws Exception {
        final TestPgpKeys owner = TestPgpKeys.withSigningSubkey("owner@example.com");
        final TestPgpKeys stranger =
            TestPgpKeys.generate("stranger@example.com").withSubkeyOf(owner);
        final TestPgpKeys binder = TestPgpKeys.generate("binder@example.com").withSubkeyOf(owner);
        ScopedKeyringContract.storeAsIs(
            (InMemoryScopedKeyring) this.keyring,
            AdminPgpKeyringTest.handAdded(
                TestPgpKeys.hex(owner.signingKeyId()), "0123456789ABCDEF0123456789ABCDEF01234567",
                owner
            )
        );
        this.keyring.add("maven", binder.armored(), null, "admin");
        final int port = this.serve(vertx, Policy.FREE);
        final byte[] data = "maven-metadata".getBytes(StandardCharsets.US_ASCII);
        final HttpResponse<Buffer> unheld = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", "maven")
                .put("public_key_armored", AdminPgpKeyringTest.text(stranger.revoked().armored()))
        );
        MatcherAssert.assertThat(
            "the other key's subkey still verifies after the stranger's copy",
            new PgpVerifier(this.keyring.trusted("maven")).verify(data, owner.sign(data)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "a revoked key the scope does not hold is not added",
            unheld.bodyAsJsonObject().getString("message"),
            new StringContains("is not added")
        );
        final HttpResponse<Buffer> held = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", "maven")
                .put("public_key_armored", AdminPgpKeyringTest.text(binder.revoked().armored()))
        );
        MatcherAssert.assertThat(
            "the other key's subkey still verifies after the binder's copy",
            new PgpVerifier(this.keyring.trusted("maven")).verify(data, owner.sign(data)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the binder verifies nothing: the other key's row does not count for it",
            held.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the other key's old row stays",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toList()),
            new IsEqual<>(
                List.of(binder.keyIdHex(), TestPgpKeys.hex(owner.signingKeyId())).stream()
                    .sorted().collect(Collectors.toList())
            )
        );
    }

    /**
     * A revoked copy of a pending key is joined with the stored copy, which
     * stays pending and can no longer be approved.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addRevokedCopyOfPendingKeyKeepsItPending(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                .put("public_key_armored", AdminPgpKeyringTest.text(second.revoked().armored()))
        );
        MatcherAssert.assertThat(
            "a revoked copy of a pending key is refused", res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the stored key stays pending",
            this.keyring.all().stream()
                .filter(row -> row.keyIdHex().equals(second.keyIdHex()))
                .map(ScopedKeyring.ScopedKey::state).collect(Collectors.toList()),
            new IsEqual<>(List.of("pending"))
        );
        MatcherAssert.assertThat(
            "and took the revocation: it cannot be approved",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST,
                AdminPgpKeyringTest.approve(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(409)
        );
    }

    /**
     * A copy that may sign, of a key whose stored copy is revoked, leaves
     * the key revoked: the answer says it verifies nothing, not that it is
     * trusted.
     *
     * @param vertx Vert.x
     * @throws Exception When the call fails
     */
    @Test
    void addCopyOfRevokedStoredKey409(final Vertx vertx) throws Exception {
        this.keyring.add(AdminPgpKeyringTest.SCOPE, first.revoked().armored(), "old", "root");
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                .put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
        );
        MatcherAssert.assertThat(
            "the stored revocation is kept, so the key is not trusted",
            res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says the stored key verifies nothing",
            res.bodyAsJsonObject().getString("message"),
            new org.hamcrest.core.StringContains("The scope holds it")
        );
    }

    @Test
    void addRefusedByKeyring400(final Vertx vertx) throws Exception {
        final ScopedKeyring memory = this.keyring;
        this.keyring = (ScopedKeyring) java.lang.reflect.Proxy.newProxyInstance(
            ScopedKeyring.class.getClassLoader(), new Class<?>[] {ScopedKeyring.class},
            (proxy, method, args) -> {
                if ("add".equals(method.getName())) {
                    throw new IllegalArgumentException("cannot be joined with its stored copy");
                }
                try {
                    return method.invoke(memory, args);
                } catch (final java.lang.reflect.InvocationTargetException err) {
                    throw err.getCause();
                }
            }
        );
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
        );
        MatcherAssert.assertThat(
            "a key the keyring refuses answers 400", res.statusCode(), new IsEqual<>(400)
        );
        MatcherAssert.assertThat(
            "with the keyring's reason", res.bodyAsJsonObject().getString("message"),
            new org.hamcrest.core.StringContains("cannot be joined")
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void approvePendingMakesTrusted(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST,
            AdminPgpKeyringTest.approve(
                second.keyIdHex().toLowerCase(java.util.Locale.ROOT), AdminPgpKeyringTest.SPELLED
            ),
            null
        );
        MatcherAssert.assertThat("approve answers 204", res.statusCode(), new IsEqual<>(204));
        MatcherAssert.assertThat(
            "the pending key is trusted",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    void approveUnknown404(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        final int port = this.serve(vertx, Policy.FREE);
        MatcherAssert.assertThat(
            "a key the scope does not hold is not approved",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST,
                AdminPgpKeyringTest.approve(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(404)
        );
        MatcherAssert.assertThat(
            "nor is a key that is trusted already",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST,
                AdminPgpKeyringTest.approve(first.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(404)
        );
        MatcherAssert.assertThat(
            "nor a key of another scope",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.POST,
                AdminPgpKeyringTest.approve(first.keyIdHex(), AdminPgpKeyringTest.OTHER), null
            ).statusCode(),
            new IsEqual<>(404)
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void approveUnusable409(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(
            AdminPgpKeyringTest.SCOPE, withdrawn.armored(), AdminPgpKeyringTest.ASKED
        );
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST,
            AdminPgpKeyringTest.approve(withdrawn.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        MatcherAssert.assertThat(
            "a key that may not sign is not approved", res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", res.bodyAsJsonObject().getString("error"),
            new IsEqual<>("pgp_key_unusable")
        );
        MatcherAssert.assertThat(
            "the key stays pending",
            this.keyring.all().stream()
                .filter(key -> key.keyIdHex().equals(withdrawn.keyIdHex()))
                .map(ScopedKeyring.ScopedKey::state).collect(Collectors.toList()),
            new IsEqual<>(List.of("pending"))
        );
    }

    @Test
    void addRevokedByRevokerInScope409(final Vertx vertx) throws Exception {
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("revoked@example.com", revoker)
            .revokedBy(revoker);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, revoker.armored(), AdminPgpKeyringTest.ASKED);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                .put("public_key_armored", AdminPgpKeyringTest.text(key.armored()))
        );
        MatcherAssert.assertThat(
            "a key its designated revoker in the scope revoked is not added",
            res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", res.bodyAsJsonObject().getString("error"),
            new IsEqual<>("pgp_key_unusable")
        );
        MatcherAssert.assertThat(
            "only the revoker's key is stored",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(revoker.keyIdHex()))
        );
    }

    @Test
    void approveRevokedByRevokerInScope409(final Vertx vertx) throws Exception {
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("revoked@example.com", revoker)
            .revokedBy(revoker);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, key.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, revoker.armored(), AdminPgpKeyringTest.ASKED);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.POST,
            AdminPgpKeyringTest.approve(key.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        MatcherAssert.assertThat(
            "a key its designated revoker in the scope revoked is not approved",
            res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", res.bodyAsJsonObject().getString("error"),
            new IsEqual<>("pgp_key_unusable")
        );
    }

    @Test
    void dropTrustedRemoves(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.add(AdminPgpKeyringTest.SCOPE, second.armored(), "second", "root");
        final int port = this.serve(vertx, Policy.FREE);
        MatcherAssert.assertThat(
            "a trusted key is dropped",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(first.keyIdHex(), AdminPgpKeyringTest.SPELLED), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "and unknown afterwards",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "a key that is not stored answers 404",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(first.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(404)
        );
        MatcherAssert.assertThat(
            "the other key is kept",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    void dropLastTrustedKey409WithoutForce(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.add("maven", first.armored(), "maven key", "root");
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.DELETE,
            AdminPgpKeyringTest.key(first.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        MatcherAssert.assertThat(
            "the last trusted key of a scope is not dropped", res.statusCode(),
            new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", res.bodyAsJsonObject().getString("error"),
            new IsEqual<>("last_trusted_key")
        );
        MatcherAssert.assertThat(
            "the key stays trusted",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "a pending key of the scope is dropped all the same",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the last key of maven is dropped: maven pins nothing on first use",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE, AdminPgpKeyringTest.key(first.keyIdHex(), "maven"),
                null
            ).statusCode(),
            new IsEqual<>(204)
        );
    }

    @Test
    void dropOfAPendingKeyKeepsTheTrustedKeyWhoseSubkeyItBinds(final Vertx vertx)
        throws Exception {
        final TestPgpKeys victim = TestPgpKeys.withSigningSubkey("victim@example.com");
        final TestPgpKeys crafted = TestPgpKeys.generate("crafted@example.com")
            .withSubkeyOf(victim);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, victim.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(
            AdminPgpKeyringTest.SCOPE, crafted.armored(), AdminPgpKeyringTest.ASKED
        );
        final int port = this.serve(vertx, Policy.FREE);
        MatcherAssert.assertThat(
            "the pending key is dropped",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(crafted.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the trusted key stays trusted",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, victim.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "only the dropped key is gone",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(victim.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the audit names the rows removed",
            this.audit.get(0).details().get("dropped"),
            new IsEqual<>(List.of(crafted.keyIdHex()))
        );
        final HttpResponse<Buffer> last = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.DELETE,
            AdminPgpKeyringTest.key(victim.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        MatcherAssert.assertThat(
            "the trusted key, now the last, is not dropped without force",
            last.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", last.bodyAsJsonObject().getString("error"),
            new IsEqual<>("last_trusted_key")
        );
    }

    @Test
    void dropReachingTheLastTrustedKeyThroughAnotherRow409(final Vertx vertx) throws Exception {
        final TestPgpKeys signer = TestPgpKeys.withSigningSubkey("signer@example.com");
        this.keyring.add(AdminPgpKeyringTest.SCOPE, signer.armored(), null, "root");
        final String sub = TestPgpKeys.hex(signer.signingKeyId());
        // A row under the id of the key's subkey, holding the whole key, as
        // 2.2.20 operators added keys by hand and a 2.3.0 pre-release stored
        // them: dropping it also drops the key's own row, which trusts that
        // subkey.
        ScopedKeyringContract.storeAsIs(
            (InMemoryScopedKeyring) this.keyring,
            new ScopedKeyring.ScopedKey(
                AdminPgpKeyringTest.SCOPE, sub, "0123456789ABCDEF0123456789ABCDEF01234567",
                AdminPgpKeyringTest.text(signer.armored()), "pending", null, "admin",
                Instant.now(), null
            )
        );
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.DELETE,
            AdminPgpKeyringTest.key(sub, AdminPgpKeyringTest.SCOPE), null
        );
        MatcherAssert.assertThat(
            "a drop that would leave the scope without a trusted key is refused",
            res.statusCode(), new IsEqual<>(409)
        );
        MatcherAssert.assertThat(
            "the answer says why", res.bodyAsJsonObject().getString("error"),
            new IsEqual<>("last_trusted_key")
        );
        MatcherAssert.assertThat(
            "without calling the pending key trusted",
            res.bodyAsJsonObject().getString("message"),
            new IsEqual<>(
                String.join(
                    "",
                    "Dropping key ", sub, " would remove the last trusted key of scope ",
                    AdminPgpKeyringTest.SCOPE, ": without a trusted key the next key offered",
                    " for the scope is pinned on first use. Add force=true to drop it"
                )
            )
        );
        MatcherAssert.assertThat(
            "the key stays trusted",
            this.keyring.trust(AdminPgpKeyringTest.SCOPE, signer.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "with force, both rows go",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.DELETE,
                AdminPgpKeyringTest.key(sub, AdminPgpKeyringTest.SCOPE) + "&force=true", null
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the audit names both rows",
            this.audit.get(0).details().get("dropped"),
            new IsEqual<>(List.of(signer.keyIdHex(), sub).stream().sorted()
                .collect(Collectors.toList()))
        );
    }

    @Test
    void dropLastTrustedKeyWithForce204(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        final HttpResponse<Buffer> res = AdminPgpKeyringTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.DELETE,
            AdminPgpKeyringTest.key(first.keyIdHex(), AdminPgpKeyringTest.SCOPE) + "&force=true",
            null
        );
        MatcherAssert.assertThat(
            "with force, the last trusted key is dropped", res.statusCode(), new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the scope has no trusted key",
            this.keyring.trustedKeys(AdminPgpKeyringTest.SCOPE), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "the drop is audited as forced",
            this.audit.get(0).details().get("force"), new IsEqual<>(true)
        );
    }

    @Test
    void markUnsignedAllowed(final Vertx vertx) throws Exception {
        this.keyring.unsignedWaiting(AdminPgpKeyringTest.SCOPE, AdminPgpKeyringTest.ASKED);
        final int port = this.serve(vertx, Policy.FREE);
        JsonArray scopes = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.GET, AdminPgpKeyringTest.SCOPES, null
        ).bodyAsJsonObject().getJsonArray("scopes");
        MatcherAssert.assertThat("one scope is marked", scopes.size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "it waits for an admin", scopes.getJsonObject(0).getString("mark"),
            new IsEqual<>("unsigned_waiting")
        );
        MatcherAssert.assertThat(
            "for the request that asked", scopes.getJsonObject(0).getString("requested_for"),
            new IsEqual<>(AdminPgpKeyringTest.ASKED)
        );
        MatcherAssert.assertThat(
            "an admin allows unsigned packages",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.PUT, AdminPgpKeyringTest.SCOPES + "/mark",
                new JsonObject().put("scope", AdminPgpKeyringTest.SPELLED)
                    .put("mark", "unsigned_allowed")
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "the scope allows them",
            this.keyring.mark(AdminPgpKeyringTest.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        scopes = AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.GET, AdminPgpKeyringTest.SCOPES, null
        ).bodyAsJsonObject().getJsonArray("scopes");
        MatcherAssert.assertThat(
            "the list names the scope in lower case", scopes.getJsonObject(0).getString("scope"),
            new IsEqual<>(AdminPgpKeyringTest.SCOPE)
        );
        MatcherAssert.assertThat(
            "the admin who marked it", scopes.getJsonObject(0).getString("marked_by"),
            new IsEqual<>("alice")
        );
        MatcherAssert.assertThat(
            "and when", scopes.getJsonObject(0).getString("marked_at").endsWith("Z"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the mark is removed again",
            AdminPgpKeyringTest.call(
                vertx, port, HttpMethod.PUT, AdminPgpKeyringTest.SCOPES + "/mark",
                new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE).put("mark", "none")
            ).statusCode(),
            new IsEqual<>(204)
        );
        MatcherAssert.assertThat(
            "a signature is expected again",
            this.keyring.mark(AdminPgpKeyringTest.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
    }

    @Test
    void nonAdmin403(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        final Policy<PermissionCollection> none = user -> new Permissions();
        final int port = this.serve(vertx, none);
        final Object[][] calls = {
            {HttpMethod.GET, AdminPgpKeyringTest.KEYS, null},
            {
                HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("public_key_armored", AdminPgpKeyringTest.text(first.armored())),
            },
            {
                HttpMethod.POST,
                AdminPgpKeyringTest.approve(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null,
            },
            {
                HttpMethod.DELETE,
                AdminPgpKeyringTest.key(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null,
            },
            {HttpMethod.GET, AdminPgpKeyringTest.SCOPES, null},
            {
                HttpMethod.PUT, AdminPgpKeyringTest.SCOPES + "/mark",
                new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                    .put("mark", "unsigned_allowed"),
            },
        };
        for (final Object[] one : calls) {
            MatcherAssert.assertThat(
                String.format("%s %s is forbidden", one[0], one[1]),
                AdminPgpKeyringTest.call(
                    vertx, port, (HttpMethod) one[0], (String) one[1], (JsonObject) one[2]
                ).statusCode(),
                new IsEqual<>(403)
            );
        }
        MatcherAssert.assertThat(
            "nothing changed",
            this.keyring.all().stream().map(ScopedKeyring.ScopedKey::state).sorted()
                .collect(Collectors.toList()),
            new IsEqual<>(List.of("pending", "trusted"))
        );
        MatcherAssert.assertThat(
            "no scope is marked", this.keyring.marks(), new IsEqual<>(List.of())
        );
    }

    @Test
    void everyMutationAudited(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        final int port = this.serve(vertx, Policy.FREE);
        AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST, AdminPgpKeyringTest.KEYS,
            new JsonObject().put("scope", AdminPgpKeyringTest.OTHER)
                .put("public_key_armored", AdminPgpKeyringTest.text(first.armored()))
        );
        AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.POST,
            AdminPgpKeyringTest.approve(second.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.DELETE,
            AdminPgpKeyringTest.key(first.keyIdHex(), AdminPgpKeyringTest.SCOPE), null
        );
        AdminPgpKeyringTest.call(
            vertx, port, HttpMethod.PUT, AdminPgpKeyringTest.SCOPES + "/mark",
            new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE).put("mark", "unsigned_allowed")
        );
        MatcherAssert.assertThat(
            "one audit event per change, in order",
            this.audit.stream().map(AuditEvent::action).collect(Collectors.toList()),
            new IsEqual<>(
                List.of("PGP_KEY_ADD", "PGP_KEY_APPROVE", "PGP_KEY_DROP", "PGP_SCOPE_MARK")
            )
        );
        MatcherAssert.assertThat(
            "each names the admin",
            this.audit.stream().map(AuditEvent::actor).distinct().collect(Collectors.toList()),
            new IsEqual<>(List.of("alice"))
        );
        MatcherAssert.assertThat(
            "each succeeded",
            this.audit.stream().allMatch(AuditEvent::success), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "each names its scope",
            this.audit.stream().map(event -> event.details().get("scope"))
                .collect(Collectors.toList()),
            new IsEqual<>(
                List.of(
                    AdminPgpKeyringTest.OTHER, AdminPgpKeyringTest.SCOPE,
                    AdminPgpKeyringTest.SCOPE, AdminPgpKeyringTest.SCOPE
                )
            )
        );
        MatcherAssert.assertThat(
            "the key events name the key",
            this.audit.subList(0, 3).stream().map(AuditEvent::target)
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(first.keyIdHex(), second.keyIdHex(), first.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the mark event names the mark",
            this.audit.get(3).details().get("mark"), new IsEqual<>("unsigned_allowed")
        );
    }

    @Test
    void invalidInputRefused(final Vertx vertx) throws Exception {
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, first.armored(), AdminPgpKeyringTest.ASKED);
        this.keyring.offer(AdminPgpKeyringTest.SCOPE, second.armored(), AdminPgpKeyringTest.ASKED);
        final int port = this.serve(vertx, Policy.FREE);
        final String armored = AdminPgpKeyringTest.text(first.armored());
        final Object[][] calls = {
            {"a blank scope filter", HttpMethod.GET, AdminPgpKeyringTest.KEYS + "?scope=%20", null},
            {
                "a blank scope", HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("scope", " ").put("public_key_armored", armored),
            },
            {
                "two keys in one block", HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put(
                    "public_key_armored",
                    AdminPgpKeyringTest.together(first.armored(), second.armored())
                ),
            },
            {
                "a v6 key", HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("public_key_armored", AdminPgpKeyringTest.v6()),
            },
            {
                "something else than a key", HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("public_key_armored", "not a key"),
            },
            {
                "no key", HttpMethod.POST, AdminPgpKeyringTest.KEYS,
                new JsonObject().put("description", "nothing"),
            },
            {
                "an approval without a scope", HttpMethod.POST,
                AdminPgpKeyringTest.KEYS + "/" + second.keyIdHex() + "/approve", null,
            },
            {
                "an approval of a malformed key id", HttpMethod.POST,
                AdminPgpKeyringTest.approve("not-a-key-id", AdminPgpKeyringTest.SCOPE), null,
            },
            {
                "a drop without a scope", HttpMethod.DELETE,
                AdminPgpKeyringTest.KEYS + "/" + second.keyIdHex(), null,
            },
            {
                "a drop with a blank scope", HttpMethod.DELETE,
                AdminPgpKeyringTest.key(second.keyIdHex(), " "), null,
            },
            {
                "a mark an admin does not set", HttpMethod.PUT,
                AdminPgpKeyringTest.SCOPES + "/mark",
                new JsonObject().put("scope", AdminPgpKeyringTest.SCOPE)
                    .put("mark", "unsigned_waiting"),
            },
            {
                "a mark without a scope", HttpMethod.PUT, AdminPgpKeyringTest.SCOPES + "/mark",
                new JsonObject().put("mark", "unsigned_allowed"),
            },
        };
        for (final Object[] one : calls) {
            MatcherAssert.assertThat(
                String.format("%s is refused with 400", one[0]),
                AdminPgpKeyringTest.call(
                    vertx, port, (HttpMethod) one[1], (String) one[2], (JsonObject) one[3]
                ).statusCode(),
                new IsEqual<>(400)
            );
        }
        MatcherAssert.assertThat(
            "nothing is stored", this.keyring.all().size(), new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "nothing is marked", this.keyring.marks(), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
    }

    /**
     * Serve the admin routes behind a fake authenticated user {@code alice}.
     *
     * @param vertx Vert.x
     * @param policy Policy of the user
     * @return Port
     * @throws Exception When the server does not start
     */
    private int serve(final Vertx vertx, final Policy<?> policy) throws Exception {
        return this.serve(vertx, policy, Optional.empty());
    }

    /**
     * Serve the admin routes behind a fake authenticated user {@code alice},
     * announcing keyring changes on a broadcast.
     *
     * @param vertx Vert.x
     * @param policy Policy of the user
     * @param bus Broadcast to the other nodes, or empty
     * @return Port
     * @throws Exception When the server does not start
     */
    private int serve(
        final Vertx vertx, final Policy<?> policy, final Optional<CacheBroadcast> bus
    ) throws Exception {
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.route().handler(
            ctx -> {
                ctx.setUser(
                    User.create(
                        new JsonObject()
                            .put(AuthTokenRest.SUB, "alice")
                            .put(AuthTokenRest.CONTEXT, "test")
                    )
                );
                ctx.next();
            }
        );
        new AdminAuthHandler(
            new InMemoryAuthSettings().dao(), null, null, policy, this.keyring, bus
        ).register(router);
        final HttpServer server = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server.actualPort();
    }

    /**
     * Call the server.
     *
     * @param vertx Vert.x
     * @param port Port
     * @param method Method
     * @param path Path and query
     * @param body JSON body, or null
     * @return Response
     * @throws Exception When the call fails
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static HttpResponse<Buffer> call(
        final Vertx vertx, final int port, final HttpMethod method, final String path,
        final JsonObject body
    ) throws Exception {
        final HttpRequest<Buffer> req = WebClient.create(vertx)
            .request(method, port, "127.0.0.1", path);
        final var future = body == null ? req.send() : req.sendJsonObject(body);
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /**
     * A trusted {@code maven} row as 2.2.20 operators added one by hand,
     * holding the whole key.
     *
     * @param id Id of the key or subkey the row is keyed by
     * @param fingerprint Fingerprint stored with it
     * @param key The key
     * @return Stored key
     */
    private static ScopedKeyring.ScopedKey handAdded(
        final String id, final String fingerprint, final TestPgpKeys key
    ) {
        return new ScopedKeyring.ScopedKey(
            "maven", id, fingerprint, AdminPgpKeyringTest.text(key.armored()), "trusted", null,
            "admin", Instant.now(), null
        );
    }

    /**
     * Path of an approval.
     *
     * @param id Key id
     * @param scope Scope
     * @return Path and query
     */
    private static String approve(final String id, final String scope) {
        return AdminPgpKeyringTest.KEYS + "/" + id + "/approve?scope="
            + AdminPgpKeyringTest.query(scope);
    }

    /**
     * Path of a key.
     *
     * @param id Key id
     * @param scope Scope
     * @return Path and query
     */
    private static String key(final String id, final String scope) {
        return AdminPgpKeyringTest.KEYS + "/" + id + "?scope=" + AdminPgpKeyringTest.query(scope);
    }

    /**
     * A query parameter value.
     *
     * @param value Value
     * @return Encoded value
     */
    private static String query(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Armored bytes as text.
     *
     * @param armored Armored bytes
     * @return Text
     */
    private static String text(final byte[] armored) {
        return new String(armored, StandardCharsets.US_ASCII);
    }

    /**
     * Key ids of listed keys.
     *
     * @param keys Listed keys
     * @return Their ids, sorted
     */
    private static List<String> ids(final JsonArray keys) {
        return keys.stream().map(JsonObject.class::cast)
            .map(key -> key.getString("key_id_hex")).sorted().collect(Collectors.toList());
    }

    /**
     * A listed key by its id.
     *
     * @param keys Listed keys
     * @param id Key id
     * @return The key
     */
    private static JsonObject find(final JsonArray keys, final String id) {
        return keys.stream().map(JsonObject.class::cast)
            .filter(key -> id.equals(key.getString("key_id_hex"))).findFirst().orElseThrow();
    }

    /**
     * Two keys in one armored block.
     *
     * @param one A key, armored
     * @param two Another key, armored
     * @return One armored block holding both
     * @throws IOException On a failure
     */
    private static String together(final byte[] one, final byte[] two) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            armor.write(AdminPgpKeyringTest.binary(one));
            armor.write(AdminPgpKeyringTest.binary(two));
        }
        return bytes.toString(StandardCharsets.US_ASCII);
    }

    /**
     * An armored key, binary.
     *
     * @param armored Armored key
     * @return Binary key
     * @throws IOException On a failure
     */
    private static byte[] binary(final byte[] armored) throws IOException {
        try (InputStream decoder = PGPUtil.getDecoderStream(new ByteArrayInputStream(armored))) {
            return decoder.readAllBytes();
        }
    }

    /**
     * An OpenPGP v6 public key, armored: the keyring keeps v4 keys only.
     *
     * @return Armored key
     * @throws Exception On a failure
     */
    private static String v6() throws Exception {
        final RSAKeyPairGenerator rsa = new RSAKeyPairGenerator();
        rsa.init(
            new RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), new SecureRandom(), 2048, 12)
        );
        final BcPGPKeyPair pair = new BcPGPKeyPair(
            PublicKeyPacket.VERSION_6, PublicKeyAlgorithmTags.RSA_GENERAL, rsa.generateKeyPair(),
            new Date()
        );
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            new PGPPublicKeyRing(List.of(pair.getPublicKey())).encode(armor);
        }
        return bytes.toString(StandardCharsets.US_ASCII);
    }
}
