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
package com.auto1.pantera.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * The RS256 key pair Pantera signs its tokens with in an integration test,
 * as the PEM files a real installation is given: {@code meta.jwt} names
 * them, by {@code ${JWT_PRIVATE_KEY_PATH}} and {@code ${JWT_PUBLIC_KEY_PATH}}
 * in a container (see {@code docker-compose/pantera/pantera.yml}) or by
 * their paths. A throwaway pair is generated once per test run and never
 * stored in the repository.
 *
 * @since 2.2.21
 */
public final class TestJwtKeys {

    /**
     * Where a container finds the private key.
     */
    public static final String PRIVATE_IN_CONTAINER = "/etc/pantera/keys/jwt-private.pem";

    /**
     * Where a container finds the public key.
     */
    public static final String PUBLIC_IN_CONTAINER = "/etc/pantera/keys/jwt-public.pem";

    /**
     * The pair of this test run.
     */
    private static TestJwtKeys run;

    /**
     * Private key, PKCS#8 PEM.
     */
    private final String priv;

    /**
     * Public key, X.509 PEM.
     */
    private final String pub;

    /**
     * Folder holding both files.
     */
    private final Path dir;

    /**
     * Ctor.
     *
     * @param priv Private key PEM
     * @param pub Public key PEM
     * @param dir Folder holding both files
     */
    private TestJwtKeys(final String priv, final String pub, final Path dir) {
        this.priv = priv;
        this.pub = pub;
        this.dir = dir;
    }

    /**
     * The key pair of this test run, generated and written at first use.
     *
     * @return Keys
     */
    public static synchronized TestJwtKeys instance() {
        if (TestJwtKeys.run == null) {
            try {
                final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
                gen.initialize(2048);
                final KeyPair pair = gen.generateKeyPair();
                final String priv = TestJwtKeys.pem("PRIVATE KEY", pair.getPrivate().getEncoded());
                final String pub = TestJwtKeys.pem("PUBLIC KEY", pair.getPublic().getEncoded());
                final Path dir = Files.createTempDirectory("pantera-it-jwt");
                dir.toFile().deleteOnExit();
                Files.writeString(dir.resolve("jwt-private.pem"), priv, StandardCharsets.US_ASCII);
                Files.writeString(dir.resolve("jwt-public.pem"), pub, StandardCharsets.US_ASCII);
                dir.resolve("jwt-private.pem").toFile().deleteOnExit();
                dir.resolve("jwt-public.pem").toFile().deleteOnExit();
                TestJwtKeys.run = new TestJwtKeys(priv, pub, dir);
            } catch (final NoSuchAlgorithmException err) {
                throw new IllegalStateException(err);
            } catch (final IOException err) {
                throw new UncheckedIOException(err);
            }
        }
        return TestJwtKeys.run;
    }

    /**
     * Private key, PKCS#8 PEM.
     *
     * @return PEM text
     */
    public String privatePem() {
        return this.priv;
    }

    /**
     * Public key, X.509 PEM.
     *
     * @return PEM text
     */
    public String publicPem() {
        return this.pub;
    }

    /**
     * File of the private key on this machine.
     *
     * @return Path
     */
    public Path privateKey() {
        return this.dir.resolve("jwt-private.pem");
    }

    /**
     * File of the public key on this machine.
     *
     * @return Path
     */
    public Path publicKey() {
        return this.dir.resolve("jwt-public.pem");
    }

    /**
     * PEM text of a DER key.
     *
     * @param type PEM type
     * @param der Encoded key
     * @return PEM text
     */
    private static String pem(final String type, final byte[] der) {
        return String.format(
            "-----BEGIN %s-----%n%s%n-----END %s-----%n",
            type,
            Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der),
            type
        );
    }
}
