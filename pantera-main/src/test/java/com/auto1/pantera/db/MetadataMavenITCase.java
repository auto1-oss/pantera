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
package com.auto1.pantera.db;

import com.auto1.pantera.asto.misc.UncheckedSupplier;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Integration test for artifact metadata
 * database.
 * @since 0.31
 */
public final class MetadataMavenITCase {

    /**
     * Password of the bootstrap {@code admin} of a server with a database.
     * Users come from the database there, and a user of
     * {@code security/users} with a {@code plain} password cannot sign in:
     * the import stores a bcrypt hash of its bcrypt hash.
     */
    static final String ADMIN_PASSWORD = "it-admin-pass-1";

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> new TestDeployment.PanteraContainer().withConfig("pantera-db.yaml")
            .withRepoConfig("maven/maven.yml", "my-maven")
            .withRepoConfig("maven/maven-proxy.yml", "my-maven-proxy")
            .withEnv("PANTERA_BOOTSTRAP_ADMIN_PASSWORD", MetadataMavenITCase.ADMIN_PASSWORD),
        () -> new TestDeployment.ClientContainer("pantera/maven-tests:1.0")
            .withWorkingDirectory("/w")
    ).withPostgres();

    @Test
    void deploysArtifactIntoMaven(final @TempDir Path temp) throws Exception {
        this.putSettingsOfAdmin("maven/maven-settings.xml");
        this.containers.putBinaryToClient(
            new TestResource("helloworld-src/pom.xml").asBytes(), "/w/pom.xml"
        );
        this.containers.assertExec(
            "Deploy failed",
            new ContainerResultMatcher(ContainerResultMatcher.SUCCESS),
            "mvn", "-B", "-q", "-s", "settings.xml", "deploy", "-Dmaven.install.skip=true"
        );
        this.containers.putBinaryToClient(
            new TestResource("snapshot-src/pom.xml").asBytes(), "/w/pom.xml"
        );
        this.containers.assertExec(
            "Deploy failed",
            new ContainerResultMatcher(ContainerResultMatcher.SUCCESS),
            "mvn", "-B", "-q", "-s", "settings.xml", "deploy", "-Dmaven.install.skip=true"
        );
        awaitDbRecords(
            this.containers, temp, rs -> new UncheckedSupplier<>(() -> rs.getInt(1) == 2).get()
        );
    }

    @Test
    void downloadFromProxy(final @TempDir Path temp) throws IOException {
        this.putSettingsOfAdmin("maven/maven-settings-proxy-metadata.xml");
        this.containers.putBinaryToClient(
            new TestResource("maven/pom-with-deps/pom.xml").asBytes(), "/w/pom.xml"
        );
        this.containers.exec("rm", "-rf", "/root/.m2");
        this.containers.assertExec(
            "Uploading dependencies failed",
            new ContainerResultMatcher(ContainerResultMatcher.SUCCESS),
            "mvn", "-s", "settings.xml", "dependency:resolve"
        );
        awaitDbRecords(
            this.containers, temp, rs -> new UncheckedSupplier<>(() -> rs.getInt(1) > 300).get()
        );
    }

    /**
     * Put Maven settings to the client, with the servers signed in as the
     * bootstrap admin.
     *
     * @param resource Settings resource, whose servers sign in as alice
     */
    private void putSettingsOfAdmin(final String resource) {
        this.containers.putBinaryToClient(
            new String(new TestResource(resource).asBytes(), StandardCharsets.UTF_8)
                .replace("<username>alice</username>", "<username>admin</username>")
                .replace(
                    "<password>123</password>",
                    String.format("<password>%s</password>", MetadataMavenITCase.ADMIN_PASSWORD)
                )
                .getBytes(StandardCharsets.UTF_8),
            "/w/settings.xml"
        );
    }

    static void awaitDbRecords(
        final TestDeployment containers, final Path temp, final Predicate<ResultSet> condition
    ) {
        // A proxy records its artifact after it read the release date from
        // the origin and the events job ran: about 12 s for a Docker Hub
        // image on a laptop. The bound is ten times that, so a slow machine
        // does not fail; the wait ends as soon as the rows are there.
        Awaitility.await().atMost(120, TimeUnit.SECONDS).until(
            () -> {
                // The database the deployment runs beside Pantera.
                final String[] address = containers.postgresAddress().split(":");
                final PGSimpleDataSource source = new PGSimpleDataSource();
                source.setServerName(address[0]);
                source.setPortNumber(Integer.parseInt(address[1]));
                source.setDatabaseName("artifacts");
                source.setUser("pantera");
                source.setPassword("pantera");
                try (
                    Connection conn = source.getConnection();
                    Statement stat = conn.createStatement()
                ) {
                    stat.execute("SELECT COUNT(*) FROM artifacts");
                    final ResultSet count = stat.getResultSet();
                    // The count is on the first row.
                    return count.next() && condition.test(count);
                } catch (final Exception ex) {
                    // If database is not available, return false to retry
                    return false;
                }
            }
        );
    }

}
