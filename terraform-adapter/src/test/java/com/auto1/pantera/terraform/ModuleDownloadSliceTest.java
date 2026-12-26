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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.RsStatus;
import java.time.Duration;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ModuleDownloadSlice}, through the routes of
 * {@link TerraformProxySlice}.
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.AvoidDuplicateLiterals")
final class ModuleDownloadSliceTest {

    /**
     * Download answer path.
     */
    private static final String PATH = "/v1/modules/example/net/aws/1.0.0/download";

    /**
     * The archive this repository serves for the version.
     */
    private static final String LINK = ModuleFixture.BASE + "/modules/example/net/aws/1.0.0.tar.gz";

    @Test
    void answers204ForTerraformRegistry() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("204", res.status(), new IsEqual<>(RsStatus.NO_CONTENT));
        MatcherAssert.assertThat(
            "the archive is ours",
            res.header("X-Terraform-Get"), new IsEqual<>(Optional.of(ModuleDownloadSliceTest.LINK))
        );
        MatcherAssert.assertThat("no body", res.body().length, new IsEqual<>(0));
        MatcherAssert.assertThat(
            "the archive is not fetched for an answer",
            fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "and nothing is stored", fix.anythingStored(), new IsEqual<>(false)
        );
    }

    @Test
    void answers200ForOpenTofuRegistry() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.tofu = true;
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("200", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the location is ours",
            res.json().getString("location"), new IsEqual<>(ModuleDownloadSliceTest.LINK)
        );
        MatcherAssert.assertThat(
            "and is not a header", res.header("X-Terraform-Get"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void subdirKept() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.location =
            "git::https://github.com/example-org/terraform-example-net//modules/vpc?ref=v1.0.0";
        MatcherAssert.assertThat(
            "Terraform's answer",
            fix.ask(ModuleDownloadSliceTest.PATH).header("X-Terraform-Get"),
            new IsEqual<>(Optional.of(ModuleDownloadSliceTest.LINK + "//modules/vpc"))
        );
        fix.tofu = true;
        MatcherAssert.assertThat(
            "OpenTofu's answer",
            fix.ask(ModuleDownloadSliceTest.PATH).json().getString("location"),
            new IsEqual<>(ModuleDownloadSliceTest.LINK + "//modules/vpc")
        );
    }

    @Test
    void blocked403() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(1)));
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("403", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "the cooldown marker",
            res.header("X-Pantera-Cooldown"), new IsEqual<>(Optional.of("blocked"))
        );
        MatcherAssert.assertThat(
            "Terraform prints the registry error",
            res.json().getJsonArray("errors").getString(0).startsWith("example/net/aws 1.0.0"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the registry is not asked where a blocked version is",
            fix.hosts.count(ModuleFixture.DOWNLOAD), new IsEqual<>(0L)
        );
    }

    @Test
    void undatedVersionAllowed() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.empty();
        MatcherAssert.assertThat(
            "a version the registry gives no date is answered",
            fix.ask(ModuleDownloadSliceTest.PATH).status(), new IsEqual<>(RsStatus.NO_CONTENT)
        );
    }

    @Test
    void undatedVersionRefusedWhileTheDatesCannotBeRead() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.empty();
        fix.v2Down = true;
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("403", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
    }

    @Test
    void failedCooldownRefuses() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.cooldown.breakDown();
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat(
            "a version not stored is refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
    }

    @Test
    void uncheckedCooldownRefuses() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.cooldown.openBreaker();
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat(
            "a version not stored that cooldown did not judge is refused",
            res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat(
            "the marker", res.header("X-Pantera-Cooldown"), new IsEqual<>(Optional.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "a short Retry-After", res.header("Retry-After"), new IsEqual<>(Optional.of("30"))
        );
    }

    @Test
    void uncheckedCooldownAnswersForAStoredVersion() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        fix.cooldown.openBreaker();
        MatcherAssert.assertThat(
            "a stored version was admitted earlier and is answered",
            fix.ask(ModuleDownloadSliceTest.PATH).status(), new IsEqual<>(RsStatus.NO_CONTENT)
        );
    }

    @Test
    void storedVersionBlockedWhileCooldownCanCheck() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(1)));
        MatcherAssert.assertThat(
            "a stored version re-dated as young is refused",
            fix.ask(ModuleDownloadSliceTest.PATH).reason(),
            new IsEqual<>(Optional.of("cooldown_active"))
        );
    }

    @Test
    void cooldownOffAsksNoDates() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.window = Duration.ZERO;
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(1)));
        MatcherAssert.assertThat(
            "answered", fix.ask(ModuleDownloadSliceTest.PATH).status(),
            new IsEqual<>(RsStatus.NO_CONTENT)
        );
        MatcherAssert.assertThat(
            "the versions list is not asked",
            fix.hosts.count("https://registry.example.com/v1/modules/example/net/aws/versions"),
            new IsEqual<>(0L)
        );
    }

    @Test
    void versionNotListedIs404() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        final ModuleFixture.Answer res = fix.ask("/v1/modules/example/net/aws/9.9.9/download");
        MatcherAssert.assertThat("404", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
    }

    @Test
    void nonGitHubSource502() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.location = "git::https://gitlab.example.com/example-org/net.git?ref=v1&token=secret";
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("502", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("module_source_unsupported"))
        );
        final String text = res.json().getJsonArray("errors").getString(0);
        MatcherAssert.assertThat(
            "the message names the source",
            text.contains("git::https://gitlab.example.com/example-org/net.git"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "but not its query", text.contains("secret"), new IsEqual<>(false)
        );
    }

    @Test
    void relativeLocationResolvedAgainstTheRegistry() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.location = "../archives/net-1.0.0.tar.gz";
        final ModuleFixture.Answer res = fix.ask(ModuleDownloadSliceTest.PATH);
        MatcherAssert.assertThat("502", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "the resolved source is named",
            res.json().getJsonArray("errors").getString(0).contains(
                "https://registry.example.com/v1/modules/example/net/aws/archives/net-1.0.0.tar.gz"
            ),
            new IsEqual<>(true)
        );
    }

    @Test
    void invalidSegment404() throws Exception {
        final ModuleFixture.Answer res = new ModuleFixture(new InMemoryStorage())
            .ask("/v1/modules/example/n%24t/aws/1.0.0/download");
        MatcherAssert.assertThat("404", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
    }
}
