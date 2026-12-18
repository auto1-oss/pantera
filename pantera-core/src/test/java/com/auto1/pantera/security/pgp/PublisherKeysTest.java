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
package com.auto1.pantera.security.pgp;

import com.auto1.pantera.http.log.LogCapture;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The keys of publishers whose signatures Pantera checks, as they publish
 * them, verify the files they signed. Their signing subkeys carry their
 * back-signatures, so requiring one changes nothing for them.
 *
 * <ul>
 *   <li>HashiCorp: {@code https://www.hashicorp.com/.well-known/pgp-key.txt};
 *       {@code terraform-provider-null} 3.3.2 {@code SHA256SUMS} and its
 *       {@code .sig} from {@code releases.hashicorp.com}, signed by the
 *       subkey {@code C820C6D5CD27AB87}.</li>
 *   <li>OpenTofu: the key {@code registry.opentofu.org} names for
 *       {@code hashicorp/null} 3.3.2, with the {@code SHA256SUMS} and
 *       {@code .sig} that answer names; its primary key signs.</li>
 *   <li>Apache Commons: the entry of {@code 2DB4F1EF...86FDC7E2A11262CB} in
 *       {@code https://downloads.apache.org/commons/KEYS}
 *       ({@code gpg --export --export-options export-minimal}), and
 *       {@code commons-cli-1.6.0.jar} with its {@code .asc} from Maven
 *       Central; its primary key signs.</li>
 * </ul>
 *
 * @since 2.2.21
 */
final class PublisherKeysTest {

    /**
     * Folder of the resources.
     */
    private static final String DIR = "pgp/publishers/";

    @ParameterizedTest
    @CsvSource({
        "hashicorp-34365D9472D7468F.asc,"
            + "hashicorp-terraform-provider-null_3.3.2_SHA256SUMS,"
            + "hashicorp-terraform-provider-null_3.3.2_SHA256SUMS.sig",
        "opentofu-0C0AF313E5FD9F80.asc,"
            + "opentofu-terraform-provider-null_3.3.2_SHA256SUMS,"
            + "opentofu-terraform-provider-null_3.3.2_SHA256SUMS.sig",
        "apache-commons-86FDC7E2A11262CB.asc,"
            + "apache-commons-cli-1.6.0.jar,"
            + "apache-commons-cli-1.6.0.jar.asc"
    })
    void publisherSignatureVerifies(final String key, final String data, final String sig) {
        final InMemoryScopedKeyring keyring = new InMemoryScopedKeyring();
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.security.pgp")) {
            keyring.add("terraform:registry.example.com/publisher", read(key), null, "admin");
            MatcherAssert.assertThat(
                "the publisher's signature verifies",
                new PgpVerifier(keyring.trusted("terraform:registry.example.com/publisher"))
                    .verify(read(data), read(sig)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "and loading the key leaves no subkey out",
                logs.action("pgp_key_read").size(), new IsEqual<>(0)
            );
        }
    }

    @ParameterizedTest
    @CsvSource({
        // Primary key (signs), the expired signing subkey and the signing
        // subkey in use; not the encryption subkey 54422F612379BA9A.
        "hashicorp-34365D9472D7468F.asc, 34365D9472D7468F B0B441097685B676 C820C6D5CD27AB87",
        // Primary key (signs); not the encryption subkey 534F621E47855EB6.
        "opentofu-0C0AF313E5FD9F80.asc, 0C0AF313E5FD9F80",
        // Primary key (signs); not the encryption subkey 59BA7BFEAD3D7F94.
        "apache-commons-86FDC7E2A11262CB.asc, 86FDC7E2A11262CB"
    })
    void everySigningKeyOfThePublisherIsKept(final String key, final String ids) {
        final Set<String> kept = ArmoredKey.keys(
            ArmoredKey.parse(read(key)).armored()
        ).keySet().stream().map(ArmoredKey::hex).collect(Collectors.toCollection(TreeSet::new));
        MatcherAssert.assertThat(
            kept, new IsEqual<>(new TreeSet<>(Set.of(ids.split(" "))))
        );
    }

    /**
     * A resource of this test.
     *
     * @param name File name
     * @return Its bytes
     */
    private static byte[] read(final String name) {
        try (InputStream res = PublisherKeysTest.class.getClassLoader()
            .getResourceAsStream(PublisherKeysTest.DIR + name)) {
            if (res == null) {
                throw new IllegalStateException("No test resource " + name);
            }
            return res.readAllBytes();
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }
}
