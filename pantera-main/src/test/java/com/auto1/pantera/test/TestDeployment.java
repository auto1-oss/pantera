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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.commons.io.IOUtils;
import org.cactoos.map.MapEntry;
import org.cactoos.map.MapOf;
import org.hamcrest.Matcher;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsAnything;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.output.OutputFrame;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Junit extension which provides latest pantera server container and client container.
 * Pantera container can be accessed from client container by {@code pantera} hostname.
 * To run a command in client container and match a result use {@code assertExec} method.
 * @since 0.19
 */
public final class TestDeployment implements BeforeEachCallback, AfterEachCallback {

    /**
     * Default name of the ClientContainer.
     */
    private static final String DEF = "pantera";

    /**
     * Pantera builder.
     */
    private final Map<String, Supplier<PanteraContainer>> asup;

    /**
     * Client builder.
     */
    private final Supplier<ClientContainer> csup;

    /**
     * Container network.
     */
    private Network net;

    /**
     * Pantera container.
     */
    private Map<String, PanteraContainer> pantera;

    /**
     * Client container.
     */
    private ClientContainer client;

    /**
     * Whether a PostgreSQL database runs beside Pantera.
     */
    private boolean database;

    /**
     * PostgreSQL database, reachable as {@code postgres:5432} on the network.
     */
    private PostgreSQLContainer<?> postgres;

    /**
     * Pantera loggers.
     */
    private final ConcurrentMap<String, Consumer<OutputFrame>> aloggers;

    /**
     * Client logger.
     */
    private final Consumer<OutputFrame> clilogger;

    /**
     * New container test.
     * @param pantera Pantera container definition
     * @param client Client container definition
     */
    public TestDeployment(final Supplier<PanteraContainer> pantera,
        final Supplier<ClientContainer> client) {
        this(new MapOf<>(new MapEntry<>(TestDeployment.DEF, pantera)), client);
    }

    /**
     * New container test.
     * @param pantera Pantera container definition
     * @param client Client container definition
     */
    public TestDeployment(final Map<String, Supplier<PanteraContainer>> pantera,
        final Supplier<ClientContainer> client) {
        this.asup = pantera;
        this.csup = client;
        this.clilogger = TestDeployment.slfjLog(TestDeployment.ClientContainer.class, "client");
        this.aloggers = new ConcurrentHashMap<>();
    }

    /**
     * Run a PostgreSQL database beside Pantera, as {@code postgres:5432} on
     * the network (database {@code artifacts}, user and password
     * {@code pantera}), started before Pantera.
     *
     * @return This deployment
     */
    public TestDeployment withPostgres() {
        this.database = true;
        return this;
    }

    /**
     * Host and port of the PostgreSQL database, as the test JVM reaches it.
     *
     * @return Host and port
     */
    public String postgresAddress() {
        return String.format(
            "%s:%d", this.postgres.getHost(), this.postgres.getMappedPort(5432)
        );
    }

    @Override
    public void beforeEach(final ExtensionContext context) throws Exception {
        this.net = Network.newNetwork();
        if (this.database) {
            this.postgres = new PostgreSQLContainer<>("postgres:15")
                .withDatabaseName("artifacts")
                .withUsername("pantera")
                .withPassword("pantera")
                .withNetwork(this.net)
                .withNetworkAliases("postgres");
            this.postgres.start();
        }
        this.pantera = this.asup.entrySet().stream()
            .map(entry -> new MapEntry<>(entry.getKey(), entry.getValue().get()))
            .map(
                entry -> new MapEntry<>(
                    entry.getKey(),
                    entry.getValue()
                        .withNetwork(this.net).withNetworkAliases(entry.getKey())
                        .withLogConsumer(
                            this.aloggers.computeIfAbsent(
                                entry.getKey(),
                                name -> TestDeployment.slfjLog(
                                    TestDeployment.PanteraContainer.class, entry.getKey()
                                )
                            )
                        )
                )
            ).collect(Collectors.toMap(MapEntry::getKey, MapEntry::getValue));
        this.client = this.csup.get()
            .withNetwork(this.net)
            .withLogConsumer(this.clilogger)
            .withCommand("tail", "-f", "/dev/null");
        this.pantera.values().forEach(GenericContainer::start);
        this.client.start();
        this.client.execInContainer("sleep", "1");
    }

    @Override
    public void afterEach(final ExtensionContext context) {
        if (this.pantera != null) {
            this.pantera.values().forEach(GenericContainer::stop);
            this.pantera.values().forEach(Startable::close);
        }
        if (this.client != null) {
            this.client.stop();
            this.client.close();
        }
        if (this.postgres != null) {
            this.postgres.stop();
        }
        if (this.net != null) {
            this.net.close();
        }
    }

    /**
     * Assert binary file in Pantera container using matcher provided.
     * @param name Pantera container name
     * @param msg Assertion message
     * @param path Path in container
     * @param matcher Matcher InputStream of content
     */
    public void assertPanteraContent(final String name, final String msg, final String path,
        final Matcher<byte[]> matcher) {
        this.pantera.get(name).copyFileFromContainer(
            path, stream -> {
                MatcherAssert.assertThat(msg, IOUtils.toByteArray(stream), matcher);
                return null;
            }
        );
    }

    /**
     * Assert binary file in Pantera container using matcher provided.
     * @param msg Assertion message
     * @param path Path in container
     * @param matcher Matcher InputStream of content
     */
    public void assertPanteraContent(final String msg, final String path,
        final Matcher<byte[]> matcher) {
        this.assertPanteraContent(TestDeployment.DEF, msg, path, matcher);
    }

    /**
     * Get binary file from Pantera container.
     * @param path Path in container
     * @return Binary data
     */
    public byte[] getPanteraContent(final String path) {
        return this.pantera.get(TestDeployment.DEF).copyFileFromContainer(
            path, IOUtils::toByteArray
        );
    }

    /**
     * Exec command in client container and assert result.
     * @param msg Assertion message on failure
     * @param matcher Exec result matcher
     * @param cmd Commands to execute
     * @throws IOException In case of client exception
     */
    public void assertExec(final String msg, final Matcher<ExecResult> matcher,
        final String... cmd) throws IOException {
        final ExecResult exec;
        try {
            exec = this.client.execInContainer(cmd);
        } catch (final InterruptedException ignore) {
            Thread.currentThread().interrupt();
            return;
        }
        MatcherAssert.assertThat(msg, exec, matcher);
    }

    /**
     * Exec command in client container and assert result.
     * @param msg Assertion message on failure
     * @param matcher Exec result matcher
     * @param cmd Command list to execute
     * @throws IOException In case of client exception
     */
    public void assertExec(final String msg, final Matcher<ExecResult> matcher,
        final List<String> cmd) throws IOException {
        this.assertExec(msg, matcher, cmd.toArray(new String[0]));
    }

    /**
     * Exec command in client container.
     * @param cmd Command list to execute
     * @return Command execution result
     * @throws IOException In case of client exception
     */
    public ExecResult exec(final String... cmd) throws IOException {
        final ExecResult exec;
        try {
            exec = this.client.execInContainer(cmd);
        } catch (final InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IOException(err);
        }
        return exec;
    }

    /**
     * Just exec command in client container and fail on error.
     * @param cmd Command list to execute
     * @throws IOException In case of client exception
     */
    public void clientExec(final String... cmd) throws IOException {
        this.assertExec(
            String.format("Failed to run `%s`", String.join(" ", cmd)),
            new ContainerResultMatcher(),
            cmd
        );
    }

    /**
     * Put binary data into Pantera container.
     * @param name Pantera container name
     * @param bin Data to put
     * @param path Path in the container
     */
    public void putBinaryToPantera(final String name, final byte[] bin, final String path) {
        this.pantera.get(name).copyFileToContainer(Transferable.of(bin), path);
    }

    /**
     * Put binary data into Pantera container.
     * @param bin Data to put
     * @param path Path in the container
     */
    public void putBinaryToPantera(final byte[] bin, final String path) {
        this.putBinaryToPantera(TestDeployment.DEF, bin, path);
    }

    /**
     * Put resource to pantera server.
     * @param name Pantera container name
     * @param res Resource path
     * @param path Pantera path
     */
    public void putResourceToPantera(final String name, final String res, final String path) {
        this.pantera.get(name).copyFileToContainer(
            MountableFile.forClasspathResource(res), path
        );
    }

    /**
     * Put resource to pantera server.
     * @param res Resource path
     * @param path Pantera path
     */
    public void putResourceToPantera(final String res, final String path) {
        this.putResourceToPantera(TestDeployment.DEF, res, path);
    }

    /**
     * Put binary data into client container.
     * @param bin Data to put
     * @param path Path in the container
     */
    public void putBinaryToClient(final byte[] bin, final String path) {
        this.client.copyFileToContainer(Transferable.of(bin), path);
    }

    /**
     * Put classpath resource into client container.
     * @param res Classpath resource
     * @param path Path in container
     */
    public void putClasspathResourceToClient(final String res, final String path) {
        final MountableFile file = MountableFile.forClasspathResource(res);
        this.client.copyFileToContainer(file, path);
    }

    /**
     * Sets up client environment for docker tests.
     * @throws IOException On error
     */
    public void setUpForDockerTests() throws IOException {
        this.setUpForDockerTests(8080);
    }

    /**
     * Sets up client environment for docker tests.
     *
     * @param ports Pantera port
     * @throws IOException On error
     */
    public void setUpForDockerTests(final int... ports) throws IOException {
        this.clientExec("apk", "add", "--update", "--no-cache", "openrc", "docker");
        // needs this command to initialize openrc directories on first call
        this.clientExec("rc-status");
        // this flag file is needed to tell openrc working in non-boot mode
        this.clientExec("touch", "/run/openrc/softlevel");
        // allow pantera:8080 insecure connection before starting docker daemon
        final StringBuilder sbl = new StringBuilder(30);
        for (final int port : ports) {
            sbl.append("--insecure-registry=pantera:").append(port).append(' ');
        }
        this.clientExec(
            "sed", "-i",
            String.format("s/DOCKER_OPTS=\"\"/DOCKER_OPTS=\"%s\"/g", sbl),
            "/etc/conf.d/docker"
        );
        this.clientExec("rc-service", "docker", "start");
        // docker daemon needs some time to start after previous command
        this.clientExec("sleep", "3");
    }

    /**
     * Returns a logger named corresponding to the class passed as parameter.
     * @param clazz Class type of container
     * @param prefix Prefix for output logs
     * @return Logger.
     */
    private static Consumer<OutputFrame> slfjLog(final Class<?> clazz, final String prefix) {
        return new Slf4jLogConsumer(
            LoggerFactory.getLogger(clazz)
        ).withPrefix(prefix);
    }

    /**
     * Pantera container builder.
     * @since 0.18
     */
    public static final class PanteraContainer extends GenericContainer<PanteraContainer> {

        /**
         * Longest wait for Pantera to start.
         */
        private static final Duration STARTUP = Duration.ofMinutes(2);

        /**
         * New default pantera container: the image test_images/build.sh builds
         * from pantera-main/Dockerfile, the definition of the published image.
         */
        public PanteraContainer() {
            this(DockerImageName.parse("pantera/pantera-tests:1.0-SNAPSHOT"));
        }

        /**
         * New pantera container with image name.
         * TieredStopAtLevel=1 reduces startup time, which is important for tests.
         *
         * @param name Image name
         */
        public PanteraContainer(final DockerImageName name) {
            super(name);
            this.withEnv("JVM_ARGS", "-XX:+TieredCompilation -XX:TieredStopAtLevel=1");
            // The image attaches the Elastic APM agent; no APM server runs here.
            this.withEnv("ELASTIC_APM_ENABLED", "false");
            // The image has no shell to wait in: a container has started when
            // Pantera says so.
            this.waitingFor(
                Wait.forLogMessage(".*Pantera started successfully.*", 1)
                    .withStartupTimeout(PanteraContainer.STARTUP)
            );
            // Pantera signs its tokens with an RS256 key pair and does not
            // start without one. The container gets it as a real one does:
            // PEM files whose paths the config reads from the environment.
            final TestJwtKeys keys = TestJwtKeys.instance();
            this.withEnv("JWT_PRIVATE_KEY_PATH", TestJwtKeys.PRIVATE_IN_CONTAINER)
                .withEnv("JWT_PUBLIC_KEY_PATH", TestJwtKeys.PUBLIC_IN_CONTAINER)
                .withCopyToContainer(
                    Transferable.of(keys.privatePem(), 0644), TestJwtKeys.PRIVATE_IN_CONTAINER
                )
                .withCopyToContainer(
                    Transferable.of(keys.publicPem(), 0644), TestJwtKeys.PUBLIC_IN_CONTAINER
                );
        }

        /**
         * New default definition.
         *
         * @return Default container definition
         */
        public static PanteraContainer defaultDefinition() {
            return new PanteraContainer().withConfig("pantera.yaml");
        }

        /**
         * With pantera config file.
         *
         * @param res Config resource name
         * @return Self
         */
        public PanteraContainer withConfig(final String res) {
            return this.withClasspathResourceMapping(
                res, "/etc/pantera/pantera.yml", BindMode.READ_ONLY
            );
        }

        /**
         * With pantera config.
         *
         * @param temp Temp directory
         * @param cfg Config
         * @return Self
         */
        public PanteraContainer withConfig(
            final Path temp,
            final String cfg
        ) {
            return this.withFileSystemBind(
                write(temp, cfg, "pantera"),
                "/etc/pantera/pantera.yml",
                BindMode.READ_ONLY
            );
        }

        /**
         * With repository configuration.
         *
         * @param temp Temp directory
         * @param config Repo config
         * @param repo Repository name
         * @return Self
         */
        public PanteraContainer withRepoConfig(
            final Path temp,
            final String config,
            final String repo
        ) {
            return this.withFileSystemBind(
                write(temp, config, repo),
                String.format("/var/pantera/repo/%s.yaml", repo),
                BindMode.READ_ONLY
            );
        }

        /**
         * With repository configuration.
         *
         * @param res Config resource path
         * @param repo Repository name
         * @return Self
         */
        public PanteraContainer withRepoConfig(final String res, final String repo) {
            return this.withClasspathResourceMapping(
                res, String.format("/var/pantera/repo/%s.yaml", repo), BindMode.READ_ONLY
            );
        }

        /**
         * With user.
         *
         * @param res User resource path
         * @param uname Username
         * @return Self
         */
        public PanteraContainer withUser(final String res, final String uname) {
            return this.withClasspathResourceMapping(
                res, String.format("/var/pantera/security/users/%s.yaml", uname), BindMode.READ_ONLY
            );
        }

        /**
         * With role.
         *
         * @param res User resource path
         * @param rname Role name
         * @return Self
         */
        public PanteraContainer withRole(final String res, final String rname) {
            return this.withClasspathResourceMapping(
                res, String.format("/var/pantera/security/roles/%s.yaml", rname), BindMode.READ_ONLY
            );
        }

        /**
         * Write yaml to a file in the temp directory.
         *
         * @param temp Temp directory
         * @param yaml Yaml content
         * @param name File name prefix
         * @return Path to the yaml resource
         */
        private static String write(
            final Path temp,
            final String yaml,
            final String name
        ) {
            try {
                final Path res = temp.resolve(
                    String.format("%s%d.yaml", name, yaml.hashCode())
                );
                if (res.toFile().exists()) {
                    Files.delete(res);
                }
                return Files.write(
                    res,
                    yaml.getBytes()
                ).toString();
            } catch (final IOException err) {
                throw new UncheckedIOException(err);
            }
        }
    }

    /**
     * Client container builder.
     * @since 0.19
     */
    public static final class ClientContainer extends GenericContainer<ClientContainer> {

        /**
         * New client container with name.
         *
         * @param name Image name
         */
        public ClientContainer(final String name) {
            super(DockerImageName.parse(name));
        }

        /**
         * New client container with custom image.
         *
         * @param image Custom docker image
         */
        public ClientContainer(final ImageFromDockerfile image) {
            super(image);
        }
    }

    /**
     * Docker test builder.
     *
     * @since 0.24
     */
    public static final class DockerTest {
        /**
         * Deployment for tests.
         */
        private final TestDeployment deployment;

        /**
         * Registry.
         */
        private final String registry;

        /**
         * List of test commands.
         */
        private final List<DockerCommand> commands;

        /**
         * Ctor.
         *
         * @param deployment Deployment for tests
         * @param registry Registry
         */
        public DockerTest(final TestDeployment deployment, final String registry) {
            this(deployment, registry, new ArrayList<>(0));
        }

        /**
         * Ctor.
         *
         * @param deployment Deployment for tests
         * @param registry Registry
         * @param commands List of test commands
         */
        public DockerTest(
            final TestDeployment deployment,
            final String registry,
            final List<DockerCommand> commands
        ) {
            this.deployment = deployment;
            this.registry = registry;
            this.commands = commands;
        }

        /**
         * Exec command and assert result.
         *
         * @throws IOException In case of exception
         */
        public void assertExec() throws IOException {
            for (final DockerCommand cmd : this.commands) {
                cmd.assertExec();
            }
        }

        /**
         * Login to Pantera as the user with name 'alice'.
         *
         * @return Self
         */
        public DockerTest loginAsAlice() {
            return this.login("alice", "123");
        }

        /**
         * Login to Pantera.
         *
         * @param user User name
         * @param pwd Password
         * @return Self
         */
        public DockerTest login(final String user, final String pwd) {
            this.commands.add(
                new DockerCommand(
                    this.deployment,
                    "Failed to login to Pantera",
                    List.of(
                        "docker", "login",
                        "--username", user,
                        "--password", pwd,
                        this.registry
                    ),
                    new ContainerResultMatcher()
                )
            );
            return this;
        }

        /**
         * Pull image.
         *
         * @param img Image
         * @return Self
         */
        public DockerTest pull(final String img) {
            return this.pull(img, new IsAnything<>());
        }

        /**
         * Pull image.
         *
         * @param img Image
         * @param stdout Expected message in stdout
         * @return Self
         */
        public DockerTest pull(final String img, final Matcher<String> stdout) {
            this.commands.add(
                new DockerCommand(
                    this.deployment,
                    String.format("Failed to pull image [image=%s]", img),
                    List.of("docker", "pull", img),
                    new ContainerResultMatcher(
                        new IsEqual<>(ContainerResultMatcher.SUCCESS),
                        stdout
                    )
                )
            );
            return this;
        }

        /**
         * Push image.
         *
         * @param img Image
         * @return Self
         */
        public DockerTest push(final String img) {
            return this.push(img, new IsAnything<>());
        }

        /**
         * Push image.
         *
         * @param img Image.
         * @param stdout Expected message in stdout
         * @return Self
         */
        public DockerTest push(final String img, final Matcher<String> stdout) {
            this.commands.add(
                new DockerCommand(
                    this.deployment,
                    String.format(
                        "Failed to push image to Pantera [image=%s]", img
                    ),
                    List.of("docker", "push", img),
                    new ContainerResultMatcher(
                        new IsEqual<>(ContainerResultMatcher.SUCCESS),
                        stdout
                    )
                )
            );
            return this;
        }

        /**
         * Create a tag {@code target} that refers to {@code source}.
         *
         * @param source Source image
         * @param target Target image
         * @return Self
         */
        public DockerTest tag(final String source, final String target) {
            this.commands.add(
                new DockerCommand(
                    this.deployment,
                    String.format(
                        "Failed to tag image [source=%s, target=%s]",
                        source, target
                    ),
                    List.of("docker", "tag", source, target),
                    new ContainerResultMatcher()
                )
            );
            return this;
        }

        /**
         * Remove image.
         *
         * @param img Image
         * @return Self
         */
        public DockerTest remove(final String img) {
            return this.remove(img, new IsAnything<>());
        }

        /**
         * Remove image.
         *
         * @param img Image
         * @param stdout Expected message in stdout
         * @return Self
         */
        public DockerTest remove(final String img, final Matcher<String> stdout) {
            this.commands.add(
                new DockerCommand(
                    this.deployment,
                    String.format(
                        "Failed to remove image from Pantera [image=%s]", img
                    ),
                    List.of("docker", "image", "rm", img),
                    new ContainerResultMatcher(
                        new IsEqual<>(ContainerResultMatcher.SUCCESS),
                        stdout
                    )
                )
            );
            return this;
        }
    }

    /**
     * Docker test command.
     *
     * @since 0.24
     */
    static final class DockerCommand {
        /**
         * Deployment for tests.
         */
        private final TestDeployment deployment;

        /**
         * Assertion message on failure.
         */
        private final String msg;

        /**
         * Command list to execute.
         */
        private final List<String> cmd;

        /**
         * Exec result matcher.
         */
        private final Matcher<ExecResult> matcher;

        /**
         * Ctor.
         *
         * @param deployment Deployment for tests
         * @param msg Assertion message on failure
         * @param cmd Command list to execute
         * @param matcher Exec result matcher
                 */
        DockerCommand(
            final TestDeployment deployment,
            final String msg,
            final List<String> cmd,
            final Matcher<ExecResult> matcher
        ) {
            this.deployment = deployment;
            this.msg = msg;
            this.cmd = cmd;
            this.matcher = matcher;
        }

        /**
         * Exec command and assert result.
         *
         * @throws IOException In case of exception
         */
        void assertExec() throws IOException {
            this.deployment.assertExec(this.msg, this.matcher, this.cmd);
        }
    }
}
