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
package com.auto1.pantera.test.vertxmain;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlSequence;
import com.amihaiemil.eoyaml.YamlSequenceBuilder;
import com.auto1.pantera.VertxMain;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.http.client.RemoteConfig;
import org.junit.jupiter.api.Assertions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.IntSupplier;

/**
 * Pantera server builder.
 */
public class TestVertxMainBuilder {

    /**
     * A port that nothing listens on, on the wildcard address or on the loopback
     * address alone. The probe socket does not reuse the address: with reuse, a
     * port bound by another program at {@code 127.0.0.1} still looks free, and
     * that program then answers the requests of the test. The port is free only
     * for the moment of the call; use {@link #build()} to retry a lost race.
     *
     * @return Port
     */
    public static int freePort() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(0));
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Creates a file storage config with {@code dir} path
     *
     * @param dir Storage path.
     * @return Config yaml.
     */
    public static YamlMapping fileStorageCfg(Path dir) {
        return Yaml.createYamlMappingBuilder()
                .add("type", "fs")
                .add("path", dir.toAbsolutePath().toString())
                .build();
    }

    private static Path createDirIfNotExists(Path dir) {
        Objects.requireNonNull(dir, "Directory cannot be null");
        try {
            return Files.exists(dir) ? dir : Files.createDirectory(dir);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Attempts to start on a fresh port when the port was taken meanwhile.
     */
    private static final int BIND_ATTEMPTS = 5;

    /**
     * Where the ports the builder picks itself come from.
     */
    private IntSupplier ports = TestVertxMainBuilder::freePort;

    /**
     * Port of the metrics endpoint; 0 when metrics are off.
     */
    private int metrics;

    /**
     * Crontab of the server; none when null.
     */
    private YamlSequence crontab;

    private final Path base;
    private final Path repos;
    private final Path security;
    private final Path users;
    private final Path roles;

    /**
     * Creates Pantera server builder.
     *
     * @param base Work directory
     */
    public TestVertxMainBuilder(Path base) {
        this.base = createDirIfNotExists(base);
        this.repos = createDirIfNotExists(this.base.resolve("repo"));
        this.security = createDirIfNotExists(this.base.resolve("security"));
        this.users = createDirIfNotExists(this.security.resolve("users"));
        this.roles = createDirIfNotExists(this.security.resolve("roles"));
    }

    /**
     * Replaces where the ports the builder picks itself come from. For tests of the
     * builder: it lets a test hand out a port that is taken.
     *
     * @param source Gives the next port
     * @return TestVertxMainBuilder
     */
    public TestVertxMainBuilder withPortSource(final IntSupplier source) {
        this.ports = source;
        return this;
    }

    /**
     * Turns metrics on, served at {@code /metrics} on the given port. The port is
     * the caller's choice and never picked anew: when it is taken,
     * {@link #build(int, int)} and {@link #build(int)} fail at once and
     * {@link #build()} fails once its attempts with other main and API ports
     * are spent.
     *
     * @param port Metrics port
     * @return TestVertxMainBuilder
     */
    public TestVertxMainBuilder withMetrics(final int port) {
        this.metrics = port;
        return this;
    }

    /**
     * Sets the crontab of the server ({@code meta.crontab}).
     *
     * @param entries Crontab entries
     * @return TestVertxMainBuilder
     */
    public TestVertxMainBuilder withCrontab(final YamlSequence entries) {
        this.crontab = entries;
        return this;
    }

    /**
     * Copies the user's security file to the server's work directory.
     *
     * @param name   Username
     * @param source Path to a user's security file
     * @return TestVertxMainBuilder
     * @throws IOException If the copy operation is failed.
     */
    public TestVertxMainBuilder withUser(String name, String source) throws IOException {
        Files.copy(
                new TestResource(source).asPath(),
                this.users.resolve(name + ".yaml")
        );
        return this;
    }

    /**
     * Copies the role's security file to the server's work directory.
     *
     * @param name   Role name
     * @param source Path to a role's security file
     * @return TestVertxMainBuilder
     * @throws IOException If the copy operation is failed.
     */
    public TestVertxMainBuilder withRole(String name, String source) throws IOException {
        Files.copy(
                new TestResource(source).asPath(),
                this.roles.resolve(name + ".yaml")
        );
        return this;
    }

    /**
     * Copies the repo config file to the server's work directory.
     *
     * @param name   Repository name
     * @param source Path to a repo config file
     * @return TestVertxMainBuilder
     * @throws IOException If the copy operation failed
     */
    public TestVertxMainBuilder withRepo(String name, String source) throws IOException {
        Files.copy(
                new TestResource(source).asPath(),
                this.repos.resolve(name + ".yml")
        );
        return this;
    }

    /**
     * Creates a docker repository config file with FS storage in the server's work directory.
     *
     * @param name Repository name
     * @param data Repository data path for FS type of storage
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerRepo(final String name, final Path data) throws IOException {
        return this.withDockerRepo(name, fileStorageCfg(data));
    }

    /**
     * Creates a docker repository config file with provided `storage` in the server's work directory.
     *
     * @param name Repository name
     * @param storage Storage definition for docker repository
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerRepo(final String name, final YamlMapping storage) throws IOException {
        saveRepoConfig(name,
            Yaml.createYamlMappingBuilder()
                .add("type", "docker")
                .add("storage", storage)
                .build()
        );
        return this;
    }

    /**
     * Creates a docker repository config file in the server's work directory.
     *
     * @param name Repository name
     * @param port Repository http server port
     * @param data Repository data path
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerRepo(String name, int port, Path data) throws IOException {
        saveRepoConfig(name,
                Yaml.createYamlMappingBuilder()
                        .add("type", "docker")
                        .add("port", String.valueOf(port))
                        .add("storage", fileStorageCfg(data))
                        .build()
        );
        return this;
    }

    /**
     * Creates a docker-proxy repository config file in the server's work directory.
     *
     * @param name    Repository name
     * @param remotes Remotes registry configs
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerProxyRepo(String name, RemoteConfig... remotes) throws IOException {
        saveRepoConfig(name,
                Yaml.createYamlMappingBuilder()
                        .add("type", "docker-proxy")
                        .add("remotes", remotesYaml(remotes))
                        .build()
        );
        return this;
    }

    /**
     * Creates a docker-proxy repository config file in the server's work directory.
     *
     * @param name    Repository name
     * @param data    Repository data path
     * @param remotes Remotes registry urls
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerProxyRepo(String name, Path data, URI... remotes) throws IOException {
        return this.withDockerProxyRepo(
            name, data,
            Arrays.stream(remotes)
                .map(uri -> new RemoteConfig(uri, 0, null, null))
                .toArray(RemoteConfig[]::new)
        );
    }

    /**
     * Creates a docker-proxy repository config file with storage in the
     * server's work directory.
     *
     * @param name    Repository name
     * @param data    Repository data path
     * @param remotes Remotes registry configs, with their credentials
     * @return TestVertxMainBuilder
     * @throws IOException If the create operation failed
     */
    public TestVertxMainBuilder withDockerProxyRepo(String name, Path data, RemoteConfig... remotes)
        throws IOException {
        saveRepoConfig(name,
                Yaml.createYamlMappingBuilder()
                        .add("type", "docker-proxy")
                        .add("remotes", remotesYaml(remotes))
                        .add("storage", fileStorageCfg(data))
                        .build()
        );
        return this;
    }

    private YamlSequence remotesYaml(RemoteConfig... remotes) {
        Assertions.assertNotEquals(0, remotes.length, "Empty remotes");
        YamlSequenceBuilder res = Yaml.createYamlSequenceBuilder();
        for (RemoteConfig cfg : remotes) {
            res = res.add(
                Yaml.createYamlMappingBuilder()
                    .add("url", cfg.uri().toString())
                    .add("priority", String.valueOf(cfg.priority()))
                    .add("username", cfg.username())
                    .add("password", cfg.pwd())
                    .build()
            );
        }
        return res.build();
    }

    /**
     * Builds and starts Pantera server on ports it picks itself. When one of
     * them was taken by another program meanwhile (a {@link BindException} in
     * the cause chain of the failure), it picks both again and starts anew,
     * up to {@code BIND_ATTEMPTS} attempts in total.
     *
     * @return TestVertxMain
     * @throws IOException If failed
     */
    public TestVertxMain build() throws IOException {
        return this.start(OptionalInt.empty());
    }

    /**
     * Builds and starts Pantera server on the given port. The port is the
     * caller's choice, often written into a repository config already, so a
     * port that is taken fails the build at once. The API port is the
     * builder's own: when it was taken meanwhile, the builder picks another one
     * and starts anew on the same main port, up to {@code BIND_ATTEMPTS}
     * attempts in total.
     *
     * @param port Pantera http server port
     * @return TestVertxMain
     * @throws IOException If failed
     */
    public TestVertxMain build(int port) throws IOException {
        return this.start(OptionalInt.of(port));
    }

    public TestVertxMain build(int port, int api) throws IOException {
        Path cfg = new MetaBuilder()
                .withRepoDir(this.repos)
                .withSecurityDir(this.security)
                .withMetrics(this.metrics)
                .withCrontab(this.crontab)
                .build(this.base);
        VertxMain server = new VertxMain(cfg, port);
        try {
            Assertions.assertEquals(port, server.start(api));
        } catch (final RuntimeException | AssertionError err) {
            server.stop();
            throw err;
        }
        return new TestVertxMain(port, server);
    }

    /**
     * Starts the server on the main port of the caller or, without one, on a
     * main port of its own, and on an API port of its own. A port of its own
     * that was taken meanwhile is picked anew: the main port and the API port
     * without a main port of the caller, the API port only with one.
     *
     * @param main Main port of the caller, if any
     * @return TestVertxMain
     * @throws IOException If failed
     */
    private TestVertxMain start(final OptionalInt main) throws IOException {
        TestVertxMain res = null;
        for (int attempt = 1; res == null; attempt++) {
            final int port = main.isPresent() ? main.getAsInt() : this.ports.getAsInt();
            final int api = this.ports.getAsInt();
            try {
                res = build(port, api);
            } catch (final RuntimeException | AssertionError err) {
                if (attempt >= BIND_ATTEMPTS || !lostPort(err)
                    || main.isPresent() && !TestVertxMainBuilder.failedOn(err, api)) {
                    throw err;
                }
            }
        }
        return res;
    }

    /**
     * Whether the start failed on the given port: a listener of the server
     * could not bind it or did not listen on it.
     *
     * @param err Failure
     * @param port Port
     * @return True if a {@link VertxMain.ListenerFailure} of that port is in the cause chain
     */
    private static boolean failedOn(final Throwable err, final int port) {
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 10; depth++) {
            if (cur instanceof VertxMain.ListenerFailure failure && failure.port() == port) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * Whether the start failed because a port was taken by another program.
     *
     * @param err Failure
     * @return True if a {@link BindException} is in the cause chain
     */
    public static boolean lostPort(final Throwable err) {
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 10; depth++) {
            if (cur instanceof BindException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void saveRepoConfig(String name, YamlMapping cfg) throws IOException {
        byte[] repo = Yaml.createYamlMappingBuilder()
                .add("repo", cfg)
                .build().toString().getBytes();
        Files.write(this.repos.resolve(name + ".yml"), repo);
    }
}
