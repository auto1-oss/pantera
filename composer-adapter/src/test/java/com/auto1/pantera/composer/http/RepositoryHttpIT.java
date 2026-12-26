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
package com.auto1.pantera.composer.http;

import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.composer.test.ComposerSimple;
import com.auto1.pantera.composer.test.HttpUrlUpload;
import com.auto1.pantera.composer.test.PackageSimple;
import com.auto1.pantera.composer.test.SourceServer;
import com.auto1.pantera.composer.test.TestAuthentication;
import com.auto1.pantera.http.misc.RandomFreePort;
import com.auto1.pantera.http.slice.LoggingSlice;
import com.auto1.pantera.http.slice.TrimPathSlice;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.vertx.VertxSliceServer;
import com.jcabi.log.Logger;
import io.vertx.reactivex.core.Vertx;
import org.cactoos.list.ListOf;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.AllOf;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Integration test for PHP Composer repository.
 */
@DisabledOnOs(OS.WINDOWS)
class RepositoryHttpIT {
    /**
     * Vertx instance for using in test.
     */
    private static final Vertx VERTX = Vertx.vertx();

    /**
     * Temporary directory.
     */
    private Path temp;

    /**
     * Path to PHP project directory.
     */
    private Path project;

    /**
     * HTTP server hosting repository.
     */
    private VertxSliceServer server;

    /**
     * HTTP source server.
     */
    private SourceServer sourceserver;

    /**
     * Repository URL.
     */
    private String url;

    /**
     * Test container.
     */
    private GenericContainer<?> cntn;

    /**
     * Server port.
     */
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        this.temp = Files.createTempDirectory("");
        this.project = this.temp.resolve("project");
        this.project.toFile().mkdirs();
        this.server = new VertxSliceServer(
            RepositoryHttpIT.VERTX,
            new LoggingSlice(
                // Mounted under the repository name, as Pantera serves it:
                // the links PhpComposer emits are rooted at /test.
                new TrimPathSlice(
                    new PhpComposer(
                        new AstoRepository(new InMemoryStorage()),
                        Policy.FREE,
                        new TestAuthentication(),
                        "test", Optional.empty()
                    ),
                    "test"
                )
            )
        );
        this.port = this.server.start();
        final int sourceport = RandomFreePort.get();
        this.sourceserver = new SourceServer(RepositoryHttpIT.VERTX, sourceport);
        Testcontainers.exposeHostPorts(this.port, sourceport);
        this.cntn = new GenericContainer<>("composer:2.0.9")
            .withCommand("tail", "-f", "/dev/null")
            .withWorkingDirectory("/home/")
            .withFileSystemBind(this.project.toString(), "/home");
        this.cntn.start();
        // Reads need credentials too: anonymous access is off by default.
        this.url = String.format(
            "http://%s:%s@host.testcontainers.internal:%s/test",
            TestAuthentication.ALICE.name(), TestAuthentication.ALICE.password(), this.port
        );
    }

    @AfterEach
    void tearDown() {
        if (this.sourceserver != null) {
            this.sourceserver.close();
        }
        this.server.stop();
        this.cntn.stop();
        try {
            FileUtils.cleanDirectory(this.temp.toFile());
            Files.deleteIfExists(this.temp);
        } catch (final IOException ex) {
            Logger.error(this, "Failed to clean directory %[exception]s", ex);
        }
    }

    @AfterAll
    static void close() {
        RepositoryHttpIT.VERTX.close();
    }

    @Test
    void shouldInstallAddedPackageWithVersion() throws Exception {
        this.addPackage();
        new ComposerSimple(this.url).writeTo(this.project.resolve("composer.json"));
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new AllOf<>(
                new ListOf<>(
                    new StringContains(false, "Installs: vendor/package:1.1.2"),
                    new StringContains(false, "- Downloading vendor/package (1.1.2)"),
                    new StringContains(
                        false,
                        "- Installing vendor/package (1.1.2): Extracting archive"
                    )
                )
            )
        );
    }

    @Test
    void shouldInstallAddedPackageWithoutVersion() throws Exception {
        new HttpUrlUpload(
            String.format("http://localhost:%s/test?version=2.3.4", this.port),
            new PackageSimple(this.sourceserver.upload()).withoutVersion()
        ).upload(Optional.of(TestAuthentication.ALICE));
        new ComposerSimple(this.url, "vendor/package", "2.3.4")
            .writeTo(this.project.resolve("composer.json"));
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new AllOf<>(
                new ListOf<>(
                    new StringContains(false, "Installs: vendor/package:2.3.4"),
                    new StringContains(false, "- Downloading vendor/package (2.3.4)"),
                    new StringContains(
                        false,
                        "- Installing vendor/package (2.3.4): Extracting archive"
                    )
                )
            )
        );
    }

    private void addPackage() throws Exception {
        new HttpUrlUpload(
            String.format("http://localhost:%s/test", this.port),
            new PackageSimple(this.sourceserver.upload()).withSetVersion()
        ).upload(Optional.of(TestAuthentication.ALICE));
    }

    private String exec(final String... command) throws Exception {
        Logger.debug(this, "Command:\n%s\n", String.join(" ", command));
        final Container.ExecResult res = this.cntn.execInContainer(command);
        final String log = String.format(
            "STDOUT:\n%s\nSTDERR:\n%s", res.getStdout(), res.getStderr()
        );
        Logger.debug(this, log);
        return log;
    }
}
