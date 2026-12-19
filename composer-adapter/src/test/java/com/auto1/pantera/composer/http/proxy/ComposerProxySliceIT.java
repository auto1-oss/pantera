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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.composer.AllPackages;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.composer.test.ComposerSimple;
import com.auto1.pantera.composer.test.EmptyZip;
import com.auto1.pantera.composer.test.PackageSimple;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.client.jetty.JettyClientSlices;
import com.auto1.pantera.http.misc.RandomFreePort;
import com.auto1.pantera.http.slice.LoggingSlice;
import com.auto1.pantera.http.slice.TrimPathSlice;
import com.auto1.pantera.vertx.VertxSliceServer;
import com.jcabi.log.Logger;
import io.vertx.reactivex.core.Vertx;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import org.cactoos.list.ListOf;
import org.hamcrest.Matcher;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.AllOf;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.apache.commons.io.FileUtils;

/**
 * Integration test for {@link ComposerProxySlice}.
 */
@DisabledOnOs(OS.WINDOWS)
final class ComposerProxySliceIT {
    /**
     * Vertx instance.
     */
    private static final Vertx VERTX = Vertx.vertx();

    /**
     * Jetty client.
     */
    private final JettyClientSlices client = new JettyClientSlices();

    /**
     * Temporary directory.
     */
    private Path tmp;

    /**
     * Vertx slice server instance.
     */
    private VertxSliceServer server;

    /**
     * Container.
     */
    private GenericContainer<?> cntn;

    /**
     * Storage.
     */
    private Storage storage;

    /**
     * Server url.
     */
    private String url;

    @BeforeEach
    void setUp() throws Exception {
        this.tmp = Files.createTempDirectory("");
        this.client.start();
        this.storage = new FileStorage(this.tmp);
    }

    /**
     * Start the proxy in front of the given upstream and the Composer container.
     * @param upstream Upstream the proxy would fetch from on a cache miss
     * @throws Exception On failure
     */
    private void begin(final URI upstream) throws Exception {
        this.server = new VertxSliceServer(
            ComposerProxySliceIT.VERTX,
            new LoggingSlice(
                // Mounted under the repository name, as Pantera serves it:
                // the links the proxy emits are rooted at /composer.
                new TrimPathSlice(
                    new ComposerProxySlice(
                        this.client,
                        upstream,
                        new AstoRepository(this.storage),
                        Authenticator.ANONYMOUS,
                        Cache.NOP
                    ),
                    "composer"
                )
            )
        );
        final int port = this.server.start();
        Testcontainers.exposeHostPorts(port);
        this.cntn = new GenericContainer<>("composer:2.0.9")
            .withCommand("tail", "-f", "/dev/null")
            .withWorkingDirectory("/home/")
            .withFileSystemBind(this.tmp.toString(), "/home");
        this.cntn.start();
        this.url = String.format("http://host.testcontainers.internal:%s/composer", port);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (this.server != null) {
            this.server.close();
        }
        this.client.stop();
        if (this.cntn != null) {
            this.cntn.stop();
        }
        try {
            FileUtils.cleanDirectory(this.tmp.toFile());
            Files.deleteIfExists(this.tmp);
        } catch (final IOException ex) {
            Logger.error(this, "Failed to clean directory %[exception]s", ex);
        }
    }

    @AfterAll
    static void close() {
        ComposerProxySliceIT.VERTX.close();
    }

    @Test
    @Tag("network")
    void installsPackageFromRemote() throws Exception {
        this.begin(URI.create("https://packagist.org"));
        new ComposerSimple(this.url, "psr/log", "1.1.3")
            .writeTo(this.tmp.resolve("composer.json"));
        new TestResource("packages-remote.json")
            .saveTo(this.storage, new Key.From("packages.json"));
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
    void installsPackageFromLocal() throws Exception {
        final String name = "pantera/d8687716-47c1-4de6-a378-0557428fcce7";
        final String vers = "1.1.2";
        // An upstream nothing listens on: the install can only succeed
        // from what the proxy already holds in its cache.
        this.begin(URI.create(String.format("http://localhost:%d", RandomFreePort.get())));
        new ComposerSimple(this.url, name, vers)
            .writeTo(this.tmp.resolve("composer.json"));
        final String pkg = new String(
            new PackageSimple("http://packages.invalid/pkg.zip", name).withSetVersion()
        );
        final BlockingStorage blocking = new BlockingStorage(this.storage);
        // The proxy reads package metadata from the cache entry <vendor>/<package>.json
        // (ComposerStorageCache) and serves it at /p2/<vendor>/<package>.json ...
        blocking.save(
            new Key.From(String.format("%s.json", name)),
            String.format("{\"packages\":{\"%s\":[%s]}}", name, pkg).getBytes()
        );
        // ... and the archive from dist/<vendor>/<package>/<version>.zip.
        blocking.save(
            new Key.From("dist", name.split("/")[0], name.split("/")[1], String.format("%s.zip", vers)),
            new EmptyZip().value()
        );
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new AllOf<>(
                new ListOf<Matcher<? super String>>(
                    new StringContains(false, String.format("Installs: %s:%s", name, vers)),
                    new StringContains(false, String.format("- Downloading %s (%s)", name, vers)),
                    new StringContains(
                        false,
                        String.format("- Installing %s (%s): Extracting archive", name, vers)
                    )
                )
            )
        );
    }

    @Test
    @Tag("network")
    void failsToInstallWhenPackageAbsent() throws Exception {
        final String name = "pantera/d8687716-47c1-4de6-a378-0557428fcce7";
        final String vers = "1.1.2";
        this.begin(URI.create("https://packagist.org"));
        new ComposerSimple(this.url, name, vers)
            .writeTo(this.tmp.resolve("composer.json"));
        new TestResource("packages.json").saveTo(this.storage, new AllPackages());
        MatcherAssert.assertThat(
            this.exec("composer", "install", "--verbose", "--no-cache"),
            new StringContains(false, String.format("Root composer.json requires %s, it could not be found in any version", name))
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
