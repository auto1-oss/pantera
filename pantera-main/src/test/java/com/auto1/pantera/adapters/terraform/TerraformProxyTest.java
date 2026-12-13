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

package com.auto1.pantera.adapters.terraform;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.terraform.TerraformProxySlice;
import com.auto1.pantera.test.TestStoragesCache;
import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link TerraformProxy}.
 *
 * @since 2.2.21
 */
final class TerraformProxyTest {

    @Test
    void absentKeyGivesDefaults() throws Exception {
        MatcherAssert.assertThat(
            TerraformProxy.downloadHosts(TerraformProxyTest.repo("")),
            new IsEqual<>(TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS)
        );
    }

    @Test
    void emptyListDeniesAll() throws Exception {
        MatcherAssert.assertThat(
            TerraformProxy.downloadHosts(TerraformProxyTest.repo("  download_hosts: []\n")),
            new IsEqual<>(Set.of())
        );
    }

    @Test
    void hostsAreLowerCased() throws Exception {
        MatcherAssert.assertThat(
            TerraformProxy.downloadHosts(
                TerraformProxyTest.repo(
                    "  download_hosts:\n    - GitHub.com\n    - cdn.example.org\n"
                )
            ),
            new IsEqual<>(Set.of("github.com", "cdn.example.org"))
        );
    }

    @Test
    void invalidEntriesAreSkipped() throws Exception {
        MatcherAssert.assertThat(
            "scheme, port, path, blank and nested entries are skipped",
            TerraformProxy.downloadHosts(
                TerraformProxyTest.repo(
                    "  download_hosts:\n    - https://github.com\n    - github.com:443\n"
                    + "    - a.com/x\n    - \"\"\n    - good.example.org\n"
                    + "    - k: v\n"
                )
            ),
            new IsEqual<>(Set.of("good.example.org"))
        );
    }

    @Test
    void allInvalidDeniesAll() throws Exception {
        MatcherAssert.assertThat(
            TerraformProxy.downloadHosts(
                TerraformProxyTest.repo("  download_hosts:\n    - http://x.com\n")
            ),
            new IsEqual<>(Set.of())
        );
    }

    @Test
    void notAListDeniesAll() throws Exception {
        MatcherAssert.assertThat(
            TerraformProxy.downloadHosts(TerraformProxyTest.repo("  download_hosts: github.com\n")),
            new IsEqual<>(Set.of())
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"github.com", "a", "cdn-1.example.org", "GitHub.COM"})
    void bareHosts(final String host) {
        Assertions.assertTrue(TerraformProxy.isBareHost(host), host);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", "https://github.com", "github.com:443", "github.com/x", " github.com",
        "git hub.com", "-a.com", "a..com", "a.com.", "*.com", "a_b.com"
    })
    void notBareHosts(final String host) {
        Assertions.assertFalse(TerraformProxy.isBareHost(host), host);
    }

    @Test
    void noRemoteFailsClearly() throws Exception {
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlInput(
                "repo:\n  type: terraform-proxy\n  storage:\n    type: fs\n    path: /tmp/tf\n"
            ).readYamlMapping(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            "tf", new Key.From("tf"), new TestStoragesCache(), false
        );
        final IllegalStateException err = Assertions.assertThrows(
            IllegalStateException.class,
            () -> new TerraformProxy(
                null, cfg, Optional.empty(), NoopCooldownService.INSTANCE,
                () -> java.time.Duration.ZERO
            )
        );
        Assertions.assertTrue(
            err.getMessage().contains("exactly one remote"), err.getMessage()
        );
    }

    private static YamlMapping repo(final String extra) throws IOException {
        return Yaml.createYamlInput("repo:\n  type: terraform-proxy\n" + extra)
            .readYamlMapping().yamlMapping("repo");
    }
}
