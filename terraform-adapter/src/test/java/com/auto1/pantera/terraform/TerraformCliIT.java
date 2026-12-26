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

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.jetty.JettyClientSlices;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.slice.TrimPathSlice;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.InMemoryScopedKeyring;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import com.auto1.pantera.vertx.VertxSliceServer;
import io.vertx.reactivex.core.Vertx;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsIterableContaining;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * The Terraform and OpenTofu CLIs against {@link TerraformProxySlice}: each
 * CLI runs {@code init} in a container, with a CLI configuration whose
 * {@code host} block points the default registry's {@code providers.v1} and
 * {@code modules.v1} at the proxy, on a configuration that requires provider
 * {@code test/dummy} 1.0.0 and module {@code test/net/aws//modules/sub}
 * 1.0.0. The proxy's upstream is {@link CliUpstream}: a registry under the
 * overridden host, the releases host of the provider and codeload, which
 * serves an archive the real {@code git archive} made ({@link GitArchive}).
 *
 * @since 2.2.21
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
@Timeout(value = 10, unit = TimeUnit.MINUTES)
final class TerraformCliIT {

    /**
     * Terraform, the version pinned.
     */
    private static final String TERRAFORM_166 = "hashicorp/terraform:1.6.6";

    /**
     * Terraform, the latest.
     */
    private static final String TERRAFORM_LATEST = "hashicorp/terraform:latest";

    /**
     * OpenTofu, the latest.
     */
    private static final String TOFU_LATEST = "ghcr.io/opentofu/opentofu:latest";

    /**
     * Repository name, the first segment of its paths.
     */
    private static final String REPO = "tf";

    /**
     * Cooldown window of the repository, as the sample configuration sets
     * it.
     */
    private static final Duration WINDOW = Duration.parse("P7D");

    /**
     * Release date of every version upstream: older than {@link #WINDOW}.
     */
    private static final Instant RELEASED =
        Instant.now().minus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);

    /**
     * Storage directory of the provider version.
     */
    private static final Key PROVIDER = new Key.From("providers/test/dummy/1.0.0");

    /**
     * Storage key of the module archive.
     */
    private static final Key MODULE = new Key.From("modules/test/net/aws/1.0.0.tar.gz");

    /**
     * Key scope of the namespace at Terraform's registry.
     */
    private static final String SCOPE = "terraform:registry.terraform.io/test";

    /**
     * A file name longer than a ustar name field.
     */
    private static final String LONG = "long-" + "x".repeat(110) + ".txt";

    /**
     * A directory path that git archive puts into the ustar prefix field.
     */
    private static final String DEEP = "modules/sub/" + "nested-directory-".repeat(4) + "end";

    /**
     * The configuration init runs on.
     */
    private static final String MAIN = String.join(
        "\n",
        "terraform {",
        "  required_providers {",
        "    dummy = {",
        "      source  = \"test/dummy\"",
        "      version = \"1.0.0\"",
        "    }",
        "  }",
        "}",
        "",
        "module \"m\" {",
        "  source  = \"test/net/aws//modules/sub\"",
        "  version = \"1.0.0\"",
        "}",
        ""
    );

    /**
     * The configuration with the provider alone.
     */
    private static final String PROVIDER_ONLY = TerraformCliIT.MAIN.substring(
        0, TerraformCliIT.MAIN.indexOf("module")
    );

    /**
     * Vert.x of the servers.
     */
    private static final Vertx VERTX = Vertx.vertx();

    /**
     * Key the registry signs with.
     */
    private static TestPgpKeys first;

    /**
     * Key the registry signs with after the first was pinned.
     */
    private static TestPgpKeys second;

    /**
     * Archive of the module repository, as {@code git archive} made it.
     */
    private static GitArchive.Archive plain;

    /**
     * Archive of the module repository with a symbolic link and long paths.
     */
    private static GitArchive.Archive linked;

    /**
     * Storage directory of the repository.
     */
    @TempDir
    Path dir;

    /**
     * Upstream.
     */
    private CliUpstream upstream;

    /**
     * Server of the upstream.
     */
    private VertxSliceServer remote;

    /**
     * Port of the upstream server.
     */
    private int upstreamPort;

    /**
     * HTTP clients of the proxy.
     */
    private JettyClientSlices clients;

    /**
     * Server of the proxy, once started.
     */
    private VertxSliceServer server;

    /**
     * Port of the proxy.
     */
    private int port;

    /**
     * Storage of the repository.
     */
    private Storage storage;

    /**
     * Keyring.
     */
    private ScopedKeyring keyring;

    /**
     * Artifact events.
     */
    private Queue<ArtifactEvent> events;

    /**
     * Containers started.
     */
    private final List<GenericContainer<?>> containers = new ArrayList<>(0);

    /**
     * Answers of the proxy: {@code <method> <path> <status> <reason>
     * <cooldown>}, the reason the proxy noted for the request and its
     * {@code X-Pantera-Cooldown} header, {@code -} when none.
     */
    private final List<String> answered = new CopyOnWriteArrayList<>();

    /**
     * Cooldown of the proxy, once started.
     */
    private WindowCooldown cooldown;

    @BeforeAll
    static void prepare(@TempDir final Path tmp) throws Exception {
        // The primary keys sign. A signing subkey of TestPgpKeys carries its
        // back-signature, as GnuPG writes it, so the CLIs would take one
        // too; the keys without a subkey keep these runs short.
        TerraformCliIT.first = TestPgpKeys.generate("Dummy Provider <first@example.com>");
        TerraformCliIT.second = TestPgpKeys.generate("Dummy Provider <second@example.com>");
        TerraformCliIT.plain = TerraformCliIT.module().archive(
            Files.createDirectories(tmp.resolve("plain")), CliUpstream.REPO, CliUpstream.TAG
        );
        TerraformCliIT.linked = TerraformCliIT.module()
            .file(TerraformCliIT.DEEP + "/main.tf", "# deep\n")
            .file("modules/sub/" + TerraformCliIT.LONG, "a file with a long name\n")
            .link("modules/sub/link.txt", TerraformCliIT.LONG)
            .archive(
                Files.createDirectories(tmp.resolve("linked")), CliUpstream.REPO, CliUpstream.TAG
            );
        System.out.printf(
            "[TerraformCliIT] module archives by git (%s): plain %d bytes, linked %d bytes%n",
            TerraformCliIT.plain.git(), TerraformCliIT.plain.bytes().length,
            TerraformCliIT.linked.bytes().length
        );
    }

    @BeforeEach
    void start() {
        this.upstream = new CliUpstream(
            TerraformCliIT.RELEASED, TerraformCliIT.first, TerraformCliIT.plain.bytes()
        );
        this.remote = new VertxSliceServer(TerraformCliIT.VERTX, this.upstream);
        this.upstreamPort = this.remote.start();
        this.clients = new JettyClientSlices();
        this.clients.start();
        this.storage = new FileStorage(this.dir);
        this.keyring = new InMemoryScopedKeyring();
        this.events = new ConcurrentLinkedQueue<>();
    }

    @AfterEach
    void stop() throws Exception {
        final List<AutoCloseable> steps = new ArrayList<>(0);
        steps.add(
            () -> System.out.printf(
                "[TerraformCliIT] the proxy answered:%n  %s%n[TerraformCliIT] it asked:%n  %s%n",
                String.join("\n  ", this.answered), String.join("\n  ", this.upstream.asked())
            )
        );
        for (final GenericContainer<?> box : this.containers) {
            steps.add(box::stop);
        }
        if (this.server != null) {
            steps.add(this.server::close);
        }
        if (this.remote != null) {
            steps.add(this.remote::close);
        }
        if (this.clients != null) {
            steps.add(this.clients::stop);
        }
        // Every step runs; the first failure is thrown, the others are
        // suppressed in it.
        Exception failed = null;
        for (final AutoCloseable step : steps) {
            try {
                step.close();
            } catch (final Exception err) {
                if (failed == null) {
                    failed = err;
                } else {
                    failed.addSuppressed(err);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    @AfterAll
    static void close() {
        TerraformCliIT.VERTX.close();
    }

    @Test
    void terraform166Init() throws Exception {
        this.proxy(CliUpstream.TERRAFORM, TerraformCliIT.WINDOW);
        final Cli cli = this.cli(TerraformCliIT.TERRAFORM_166, CliUpstream.TERRAFORM);
        this.installed(cli, cli.init("config"), CliUpstream.TERRAFORM);
    }

    @Test
    void terraformLatestInit() throws Exception {
        this.proxy(CliUpstream.TERRAFORM, TerraformCliIT.WINDOW);
        final Cli cli = this.cli(TerraformCliIT.TERRAFORM_LATEST, CliUpstream.TERRAFORM);
        this.installed(cli, cli.init("config"), CliUpstream.TERRAFORM);
    }

    @Test
    void tofuInit() throws Exception {
        this.proxy(CliUpstream.TOFU, TerraformCliIT.WINDOW);
        final Cli cli = this.cli(TerraformCliIT.TOFU_LATEST, CliUpstream.TOFU);
        this.installed(cli, cli.init("config"), CliUpstream.TOFU);
    }

    @Test
    void initFailsForBlockedVersion() throws Exception {
        this.proxy(CliUpstream.TERRAFORM, Duration.parse("P3650D"));
        final Cli cli = this.cli(TerraformCliIT.TERRAFORM_166, CliUpstream.TERRAFORM);
        final Container.ExecResult res = cli.init("config");
        MatcherAssert.assertThat(
            "init fails:\n" + Cli.output(res), res.getExitCode(), new IsNot<>(new IsEqual<>(0))
        );
        MatcherAssert.assertThat(
            "the module's versions list is refused by cooldown",
            this.answered,
            new IsIterableContaining<>(
                new IsEqual<>(
                    "GET /tf/v1/modules/test/net/aws/versions 403 cooldown_active all-blocked"
                )
            )
        );
        final Container.ExecResult provider = cli.init("provider", TerraformCliIT.PROVIDER_ONLY);
        MatcherAssert.assertThat(
            "init of the provider alone fails:\n" + Cli.output(provider),
            provider.getExitCode(), new IsNot<>(new IsEqual<>(0))
        );
        MatcherAssert.assertThat(
            "the provider's versions list is refused by cooldown",
            this.answered,
            new IsIterableContaining<>(
                new IsEqual<>(
                    "GET /tf/v1/providers/test/dummy/versions 403 cooldown_active all-blocked"
                )
            )
        );
        MatcherAssert.assertThat(
            "cooldown blocked the module version and the provider version as fresh releases",
            this.cooldown.blocks().stream().distinct().sorted().toList(),
            new IsEqual<>(
                List.of(
                    "test/dummy 1.0.0 FRESH_RELEASE", "test/net/aws 1.0.0 FRESH_RELEASE"
                )
            )
        );
        MatcherAssert.assertThat(
            "nothing of the provider is stored",
            this.listed(TerraformCliIT.PROVIDER), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "the module archive is not stored",
            this.storage.exists(TerraformCliIT.MODULE).join(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "neither the releases host nor codeload is asked",
            this.upstream.asked().stream().filter(
                url -> url.contains(CliUpstream.RELEASES) || url.contains(CliUpstream.CODELOAD)
            ).toList(),
            new IsEqual<>(List.of())
        );
    }

    @Test
    void initFailsForPendingKey() throws Exception {
        this.proxy(CliUpstream.TERRAFORM, TerraformCliIT.WINDOW);
        final Cli cli = this.cli(TerraformCliIT.TERRAFORM_166, CliUpstream.TERRAFORM);
        final Container.ExecResult pinned = cli.init("first");
        MatcherAssert.assertThat(
            "the first init pins the registry's key:\n" + Cli.output(pinned),
            pinned.getExitCode(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "the first key is pinned",
            this.keyring.trust(TerraformCliIT.SCOPE, TerraformCliIT.first.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        // The provider version leaves the cache; the registry signs with
        // another key from now on.
        this.awaitStored(new Key.From(TerraformCliIT.PROVIDER, CliUpstream.zipName(cli.arch())));
        for (final Key key : this.storage.list(TerraformCliIT.PROVIDER).join()) {
            this.storage.delete(key).join();
        }
        this.upstream.sign(TerraformCliIT.second);
        final int mark = this.upstream.asked().size();
        final Container.ExecResult res = cli.init("second");
        MatcherAssert.assertThat(
            "init fails:\n" + Cli.output(res), res.getExitCode(), new IsNot<>(new IsEqual<>(0))
        );
        MatcherAssert.assertThat(
            "the download answer is refused",
            this.answered,
            new IsIterableContaining<>(
                new IsEqual<>(
                    String.format(
                        "GET /tf/v1/providers/test/dummy/1.0.0/download/linux/%s 403 %s -",
                        cli.arch(), "untrusted_key"
                    )
                )
            )
        );
        MatcherAssert.assertThat(
            "no package was asked of the releases host after the first init",
            this.upstream.asked().subList(mark, this.upstream.asked().size()).stream()
                .filter(
                    url -> url.startsWith("https://" + CliUpstream.RELEASES + "/")
                        && url.endsWith(".zip")
                ).toList(),
            new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "the second key waits for an admin",
            this.keyring.trust(TerraformCliIT.SCOPE, TerraformCliIT.second.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "the first key stays pinned",
            this.keyring.trust(TerraformCliIT.SCOPE, TerraformCliIT.first.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "nothing of the provider is stored again",
            this.listed(TerraformCliIT.PROVIDER), new IsEqual<>(List.of())
        );
    }

    @Test
    void terraform166InitWithLinkAndLongPaths() throws Exception {
        MatcherAssert.assertThat(
            "git archive wrote PAX headers for the long path and the long link target",
            GitArchive.paxKeys(TerraformCliIT.linked.bytes(), 'x'),
            new IsEqual<>(List.of("linkpath", "path"))
        );
        MatcherAssert.assertThat(
            "git archive wrote the commit in the global PAX header",
            GitArchive.paxKeys(TerraformCliIT.linked.bytes(), 'g'),
            new IsEqual<>(List.of("comment"))
        );
        this.upstream.serve(TerraformCliIT.linked.bytes());
        this.proxy(CliUpstream.TERRAFORM, TerraformCliIT.WINDOW);
        final Cli cli = this.cli(TerraformCliIT.TERRAFORM_166, CliUpstream.TERRAFORM);
        this.installed(cli, cli.init("config"), CliUpstream.TERRAFORM);
        final Tgz.Read stored = Tgz.read(
            this.storage.value(TerraformCliIT.MODULE).join().asBytes()
        );
        MatcherAssert.assertThat(
            "the stored archive keeps the link",
            stored.names(),
            new IsIterableContaining<>(
                new IsEqual<>("link modules/sub/link.txt -> " + TerraformCliIT.LONG)
            )
        );
        MatcherAssert.assertThat(
            "the stored archive keeps the file with the long name",
            stored.names(),
            new IsIterableContaining<>(new IsEqual<>("file modules/sub/" + TerraformCliIT.LONG))
        );
        MatcherAssert.assertThat(
            "the stored archive keeps the deep directory",
            stored.names(),
            new IsIterableContaining<>(new IsEqual<>("file " + TerraformCliIT.DEEP + "/main.tf"))
        );
        MatcherAssert.assertThat(
            "the CLI unpacked the file with the long name",
            cli.test("-f", "config/.terraform/modules/m/modules/sub/" + TerraformCliIT.LONG),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the CLI unpacked the deep directory",
            cli.test("-f", "config/.terraform/modules/m/" + TerraformCliIT.DEEP + "/main.tf"),
            new IsEqual<>(true)
        );
        System.out.printf(
            "[TerraformCliIT] module unpacked by the CLI:%n%s%n",
            cli.exec("ls", "-la", "/work/config/.terraform/modules/m/modules/sub").getStdout()
        );
    }

    /**
     * The repository of the module: a root module and {@code modules/sub}.
     *
     * @return Repository
     */
    private static GitArchive module() {
        return new GitArchive()
            .file("main.tf", "output \"root\" {\n  value = \"root\"\n}\n")
            .file("modules/sub/main.tf", "output \"sub\" {\n  value = \"sub\"\n}\n");
    }

    /**
     * Start the proxy of a registry.
     *
     * @param registry Host of the registry
     * @param window Cooldown window
     */
    private void proxy(final String registry, final Duration window) {
        final Supplier<Duration> span = () -> window;
        this.cooldown = new WindowCooldown(span);
        final Slice proxy = new TerraformProxySlice(
            CliUpstream.clients(this.clients, this.upstreamPort),
            URI.create("https://" + registry), this.storage, TerraformCliIT.REPO,
            this.cooldown, this.keyring, new InMemoryShasumPins(),
            Set.of(CliUpstream.RELEASES, CliUpstream.CODELOAD), Optional.of(this.events), span
        );
        final Slice trimmed = new TrimPathSlice(proxy, TerraformCliIT.REPO);
        this.server = new VertxSliceServer(
            TerraformCliIT.VERTX,
            (line, headers, body) -> {
                // A reason slot, as the server's edge opens one: the proxy
                // notes there why it does not answer 2xx.
                final String slot = RequestReasons.instance().open();
                return trimmed.response(
                    line,
                    headers.copy()
                        .add(
                            ClientBaseUrl.HEADER,
                            new ClientBaseUrl(headers).absolute("/" + TerraformCliIT.REPO)
                        )
                        .add(RequestReasons.SLOT_HEADER, slot),
                    body
                ).thenApply(
                    res -> {
                        this.answered.add(
                            String.format(
                                "%s %s %d %s %s", line.method().value(), line.uri().getPath(),
                                res.status().code(),
                                RequestReasons.instance().close(slot).orElse("-"),
                                res.headers().values("X-Pantera-Cooldown").stream()
                                    .findFirst().orElse("-")
                            )
                        );
                        return res;
                    }
                );
            }
        );
        this.port = this.server.start();
        Testcontainers.exposeHostPorts(this.port);
    }

    /**
     * Start a CLI container with the CLI configuration that points a
     * registry at the proxy.
     *
     * @param image Image
     * @param registry Host the configuration overrides
     * @return CLI
     */
    @SuppressWarnings("resource")
    private Cli cli(final String image, final String registry) {
        final GenericContainer<?> box = new GenericContainer<>(DockerImageName.parse(image))
            .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("tail", "-f", "/dev/null"))
            .withEnv("TF_CLI_CONFIG_FILE", "/work/cli.tfrc")
            .withEnv("CHECKPOINT_DISABLE", "1")
            .withEnv("TF_IN_AUTOMATION", "1")
            .withWorkingDirectory("/work");
        this.containers.add(box);
        box.start();
        final String base = String.format(
            "http://host.testcontainers.internal:%d/%s", this.port, TerraformCliIT.REPO
        );
        box.copyFileToContainer(
            Transferable.of(
                String.join(
                    "\n",
                    String.format("host \"%s\" {", registry),
                    "  services = {",
                    String.format("    \"providers.v1\" = \"%s/v1/providers/\",", base),
                    String.format("    \"modules.v1\"   = \"%s/v1/modules/\"", base),
                    "  }",
                    "}",
                    ""
                )
            ),
            "/work/cli.tfrc"
        );
        return new Cli(box, image);
    }

    /**
     * Check a successful init: the CLI's exit code, what the repository
     * stored, and what the CLI unpacked.
     *
     * @param cli CLI
     * @param res Result of init
     * @param registry Host of the registry
     * @throws Exception On failure
     */
    private void installed(final Cli cli, final Container.ExecResult res, final String registry)
        throws Exception {
        MatcherAssert.assertThat(
            "init succeeds:\n" + Cli.output(res), res.getExitCode(), new IsEqual<>(0)
        );
        final String arch = cli.arch();
        this.awaitStored(new Key.From(TerraformCliIT.PROVIDER, CliUpstream.zipName(arch)));
        this.awaitStored(TerraformCliIT.MODULE);
        MatcherAssert.assertThat(
            "the CLI installed the provider",
            cli.test(
                "-f",
                String.format(
                    "config/.terraform/providers/%s/test/dummy/1.0.0/linux_%s/%s",
                    registry, arch, "terraform-provider-dummy_v1.0.0"
                )
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the CLI found the module's subdirectory at the root of the archive",
            cli.test("-f", "config/.terraform/modules/m/modules/sub/main.tf"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the CLI wrote the lock file",
            cli.exec("cat", "/work/config/.terraform.lock.hcl").getStdout(),
            new StringContains(String.format("provider \"%s/test/dummy\"", registry))
        );
        MatcherAssert.assertThat(
            "the key is pinned in the namespace's scope",
            this.keyring.trust(
                String.format("terraform:%s/test", registry), TerraformCliIT.first.signingKeyId()
            ),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "one artifact event per version",
            this.awaitEvents(2),
            new IsEqual<>(List.of("test/dummy 1.0.0", "test/net/aws 1.0.0"))
        );
        MatcherAssert.assertThat(
            "codeload was asked for the ref's archive over https",
            this.upstream.asked(),
            new IsIterableContaining<>(
                new IsEqual<>("https://" + CliUpstream.CODELOAD + CliUpstream.ARCHIVE)
            )
        );
    }

    /**
     * Wait for artifact events.
     *
     * @param count How many
     * @return Events queued, {@code <name> <version>}, sorted
     * @throws InterruptedException When interrupted
     */
    private List<String> awaitEvents(final int count) throws InterruptedException {
        for (int tick = 0; tick < 300 && this.events.size() < count; tick += 1) {
            Thread.sleep(100L);
        }
        return this.events.stream()
            .map(event -> event.artifactName() + " " + event.artifactVersion())
            .sorted()
            .toList();
    }

    /**
     * Keys stored under a prefix.
     *
     * @param prefix Prefix
     * @return Keys, as text
     */
    private List<String> listed(final Key prefix) {
        return this.storage.list(prefix).join().stream().map(Key::string).sorted().toList();
    }

    /**
     * Wait for a key to be stored: a download is stored once its body has
     * been sent.
     *
     * @param key Key
     * @throws InterruptedException When interrupted
     */
    private void awaitStored(final Key key) throws InterruptedException {
        boolean found = false;
        for (int tick = 0; tick < 300 && !found; tick += 1) {
            found = this.storage.exists(key).join();
            if (!found) {
                Thread.sleep(100L);
            }
        }
        MatcherAssert.assertThat(
            String.format("%s is stored", key.string()), found, new IsEqual<>(true)
        );
    }

    /**
     * A CLI in its container.
     *
     * @since 2.2.21
     */
    private static final class Cli {

        /**
         * Container.
         */
        private final GenericContainer<?> box;

        /**
         * Image.
         */
        private final String image;

        /**
         * Ctor.
         *
         * @param box Container
         * @param image Image
         */
        Cli(final GenericContainer<?> box, final String image) {
            this.box = box;
            this.image = image;
        }

        /**
         * Run init in a new directory with {@link #MAIN}.
         *
         * @param name Directory under {@code /work}
         * @return Result
         * @throws Exception On failure to run it
         */
        Container.ExecResult init(final String name) throws Exception {
            return this.init(name, TerraformCliIT.MAIN);
        }

        /**
         * Run init in a new directory with a configuration.
         *
         * @param name Directory under {@code /work}
         * @param config The configuration
         * @return Result
         * @throws Exception On failure to run it
         */
        Container.ExecResult init(final String name, final String config) throws Exception {
            this.box.copyFileToContainer(
                Transferable.of(config), String.format("/work/%s/main.tf", name)
            );
            final String bin;
            if (this.image.contains("opentofu")) {
                bin = "tofu";
            } else {
                bin = "terraform";
            }
            final Container.ExecResult res = this.exec(
                bin, String.format("-chdir=/work/%s", name), "init", "-no-color", "-input=false"
            );
            System.out.printf(
                "[TerraformCliIT] %s: %s init in /work/%s exited %d%n%s%n",
                this.image, bin, name, res.getExitCode(), Cli.output(res)
            );
            return res;
        }

        /**
         * Architecture of the CLI, as it names platforms.
         *
         * @return {@code amd64} or {@code arm64}
         * @throws Exception On failure to ask
         */
        String arch() throws Exception {
            final String machine = this.exec("uname", "-m").getStdout().trim();
            final String res;
            if ("aarch64".equals(machine) || "arm64".equals(machine)) {
                res = "arm64";
            } else {
                res = "amd64";
            }
            return res;
        }

        /**
         * Test a path under {@code /work}.
         *
         * @param flag Flag of {@code test}
         * @param path Path under {@code /work}
         * @return Whether it holds
         * @throws Exception On failure to ask
         */
        boolean test(final String flag, final String path) throws Exception {
            return this.exec("test", flag, "/work/" + path).getExitCode() == 0;
        }

        /**
         * Run a command.
         *
         * @param cmd Command
         * @return Result
         * @throws Exception On failure to run it
         */
        Container.ExecResult exec(final String... cmd) throws Exception {
            return this.box.execInContainer(StandardCharsets.UTF_8, cmd);
        }

        /**
         * What a command printed.
         *
         * @param res Result
         * @return Standard output and error
         */
        static String output(final Container.ExecResult res) {
            return res.getStdout() + res.getStderr();
        }
    }

    /**
     * Cooldown of a window: a version released inside the window is blocked
     * until the window has passed; a version without a date is allowed, as
     * the proxy allows it.
     *
     * @since 2.2.21
     */
    private static final class WindowCooldown implements CooldownService {

        /**
         * Window.
         */
        private final Supplier<Duration> window;

        /**
         * Blocks made: {@code <artifact> <version> <reason>}.
         */
        private final List<String> made = new CopyOnWriteArrayList<>();

        /**
         * Ctor.
         *
         * @param window Window
         */
        WindowCooldown(final Supplier<Duration> window) {
            this.window = window;
        }

        /**
         * Blocks made so far.
         *
         * @return {@code <artifact> <version> <reason>}, in order
         */
        List<String> blocks() {
            return this.made;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return inspector.releaseDate(request.artifact(), request.version())
                .thenApply(date -> this.judged(request, date));
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            return CompletableFuture.completedFuture(this.judged(request, date));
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

        /**
         * Judge a release date.
         *
         * @param request Request
         * @param date Release date
         * @return Result
         */
        private CooldownResult judged(final CooldownRequest request, final Optional<Instant> date) {
            final Instant now = Instant.now();
            final CooldownResult res;
            if (date.isPresent() && date.get().plus(this.window.get()).isAfter(now)) {
                this.made.add(
                    String.join(
                        " ", request.artifact(), request.version(),
                        CooldownReason.FRESH_RELEASE.name()
                    )
                );
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE, now,
                        date.get().plus(this.window.get()), List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return res;
        }
    }
}
