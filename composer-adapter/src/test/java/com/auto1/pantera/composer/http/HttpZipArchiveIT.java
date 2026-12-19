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

import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.composer.test.ComposerSimple;
import com.auto1.pantera.composer.test.HttpUrlUpload;
import com.auto1.pantera.composer.test.TestAuthentication;
import com.auto1.pantera.http.misc.RandomFreePort;
import com.auto1.pantera.http.slice.LoggingSlice;
import com.auto1.pantera.http.slice.TrimPathSlice;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.vertx.VertxSliceServer;
import com.jcabi.log.Logger;
import io.vertx.reactivex.core.Vertx;
import org.cactoos.list.ListOf;
import org.hamcrest.Matcher;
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
import java.util.LinkedList;
import java.util.Optional;
import java.util.Queue;

/**
 * Integration test for PHP Composer repository for working
 * with archive in ZIP format.
 */
@DisabledOnOs(OS.WINDOWS)
final class HttpZipArchiveIT {
    /**
     * Vertx instance for using in test.
     */
    private static final Vertx VERTX = Vertx.vertx();

    /**
     * Temporary directory.
     */
    private Path tmp;

    /**
     * HTTP server hosting repository.
     */
    private VertxSliceServer server;

    /**
     * Test container.
     */
    private GenericContainer<?> cntn;

    /**
     * Server url.
     */
    private String url;

    /**
     * Server port.
     */
    private int port;

    /**
     * Artifact events.
     */
    private Queue<ArtifactEvent> events;

    @BeforeEach
    void setUp() throws IOException {
        this.tmp = Files.createTempDirectory("");
        this.port = RandomFreePort.get();
        this.url = String.format("http://host.testcontainers.internal:%s/test", this.port);
        this.events = new LinkedList<>();
        final AstoRepository asto = new AstoRepository(
            new FileStorage(this.tmp), Optional.of(this.url)
        );
        this.server = new VertxSliceServer(
            HttpZipArchiveIT.VERTX,
            new LoggingSlice(
                // Mounted under the repository name, as Pantera serves it:
                // the links PhpComposer emits are rooted at /test.
                new TrimPathSlice(
                    new PhpComposer(
                        asto,  Policy.FREE, new TestAuthentication(),
                        "test", Optional.of(this.events)
                    ),
                    "test"
                )
            ),
            this.port
        );
        this.server.start();
        Testcontainers.exposeHostPorts(this.port);
        this.cntn = new GenericContainer<>("composer:2.0.9")
            .withCommand("tail", "-f", "/dev/null")
            .withWorkingDirectory("/home/")
            .withFileSystemBind(this.tmp.toString(), "/home");
        this.cntn.start();
    }

    @AfterEach
    void tearDown() {
        this.server.stop();
        this.cntn.stop();
        try {
            FileUtils.cleanDirectory(this.tmp.toFile());
            Files.deleteIfExists(this.tmp);
        } catch (final IOException ex) {
            Logger.error(this, "Failed to clean directory %[exception]s", ex);
        }
    }

    @AfterAll
    static void close() {
        HttpZipArchiveIT.VERTX.close();
    }

    @Test
    void shouldInstallAddedPackageThroughComposerRepo() throws Exception {
        this.addArchive();
        MatcherAssert.assertThat("One event was added to queue", this.events.size() == 1);
        new ComposerSimple(
            String.format(
                "http://%s:%s@host.testcontainers.internal:%s/test",
                TestAuthentication.ALICE.name(), TestAuthentication.ALICE.password(), this.port
            ),
            "psr/log", "1.1.3"
        )
            .writeTo(this.tmp.resolve("composer.json"));
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new AllOf<>(
                new ListOf<Matcher<? super String>>(
                    new StringContains(false, "Installs: psr/log:1.1.3"),
                    new StringContains(false, "- Downloading psr/log (1.1.3)"),
                    new StringContains(
                        false,
                        "- Installing psr/log (1.1.3): Extracting archive"
                    )
                )
            )
        );
    }

    @Test
    void shouldInstallAddedPackageThroughArtifactsRepo() throws Exception {
        this.addArchive();
        MatcherAssert.assertThat("One event was added to queue", this.events.size() == 1);
        this.writeComposer("artifacts");
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new AllOf<>(
                new ListOf<>(
                    new StringContains(false, "Installs: psr/log:1.1.3"),
                    new StringContains(false, "- Downloading psr/log (1.1.3)"),
                    new StringContains(
                        false,
                        "- Installing psr/log (1.1.3): Extracting archive"
                    )
                )
            )
        );
    }

    @Test
    void shouldFailGetAbsentInArtifactsPackage() throws Exception {
        this.tmp.resolve("artifacts").toFile().mkdir();
        this.writeComposer("artifacts");
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new StringContains(
                "Root composer.json requires psr/log, it could not be found in any version"
            )
        );
    }

    @Test
    void shouldFailGetPackageInCaseOfWrongUrl() throws Exception {
        final String wrong = "wrongfolder";
        this.tmp.resolve(wrong).toFile().mkdir();
        this.addArchive();
        this.writeComposer(wrong);
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new StringContains(
                "Root composer.json requires psr/log, it could not be found in any version"
            )
        );
    }

    private void addArchive() throws Exception {
        final String name = "log-1.1.3.zip";
        new HttpUrlUpload(
            String.format("http://localhost:%d/test/%s", this.port, name),
            new TestResource(name).asBytes()
        ).upload(Optional.of(TestAuthentication.ALICE));
    }

    private void writeComposer(final String path) throws IOException {
        Files.write(
            this.tmp.resolve("composer.json"),
            String.join(
                "",
                "{",
                "\"repositories\": [",
                String.format("{\"type\": \"artifact\", \"url\": \"%s\"},", path),
                "{\"packagist.org\": false}",
                "],",
                "\"require\": { \"psr/log\": \"1.1.3\" }",
                "}"
            ).getBytes()
        );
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
