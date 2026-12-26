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
package com.auto1.pantera.npm;

import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import org.cactoos.map.MapEntry;
import org.hamcrest.core.IsEqual;
import org.hamcrest.text.StringContainsInOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Integration test for {@link com.auto1.pantera.npm.proxy.http.NpmProxySlice}.
 * @since 0.13
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
final class NpmProxyITCase {

    /**
     * Project name.
     */
    private static final String PROJ = "@hello/simple-npm-project";

    /**
     * Added npm project line.
     */
    private static final String ADDED_PROJ = String.format("+ %s@1.0.1", NpmProxyITCase.PROJ);

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        Map.ofEntries(
            new MapEntry<>(
                "pantera",
                () -> TestDeployment.PanteraContainer.defaultDefinition()
                    .withRepoConfig("npm/npm.yml", "my-npm")
                    .withUser("security/users/alice.yaml", "alice")
            ),
            new MapEntry<>(
                "pantera-proxy",
                () -> TestDeployment.PanteraContainer.defaultDefinition()
                    .withRepoConfig("npm/npm-proxy.yml", "my-npm-proxy")
                    .withRepoConfig("npm/npm-proxy-port.yml", "my-npm-proxy-port")
                    .withUser("security/users/alice.yaml", "alice")
                    .withExposedPorts(8081)
            )
        ),
        () -> new TestDeployment.ClientContainer("node:14-alpine")
            .withWorkingDirectory("/w")
    );

    @BeforeEach
    void signIn() {
        // npm 6 keys the credentials of a registry URL without a trailing
        // slash (--registry http://pantera-proxy:8080/my-npm-proxy) on its
        // host and port.
        final String auth = Base64.getEncoder().encodeToString(
            "alice:123".getBytes(StandardCharsets.UTF_8)
        );
        this.containers.putBinaryToClient(
            String.join(
                "\n",
                String.format("//pantera-proxy:8080/:_auth=%s", auth),
                String.format("//pantera-proxy:8081/:_auth=%s", auth),
                ""
            ).getBytes(StandardCharsets.UTF_8),
            "/root/.npmrc"
        );
    }

    @ParameterizedTest
    @CsvSource({
        "8080,my-npm-proxy",
        "8081,my-npm-proxy-port"
    })
    void installFromProxy(final String port, final String repo) throws Exception {
        this.containers.putBinaryToPantera(
            "pantera",
            new TestResource(
                String.format("npm/storage/%s/meta.json", NpmProxyITCase.PROJ)
            ).asBytes(),
            String.format("/var/pantera/data/my-npm/%s/meta.json", NpmProxyITCase.PROJ)
        );
        final byte[] tgz = new TestResource(
            String.format("npm/storage/%s/-/%s-1.0.1.tgz", NpmProxyITCase.PROJ, NpmProxyITCase.PROJ)
        ).asBytes();
        this.containers.putBinaryToPantera(
            "pantera", tgz,
            String.format(
                "/var/pantera/data/my-npm/%s/-/%s-1.0.1.tgz",
                NpmProxyITCase.PROJ, NpmProxyITCase.PROJ
            )
        );
        this.containers.assertExec(
            "Package was not installed",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContainsInOrder(
                    Arrays.asList(NpmProxyITCase.ADDED_PROJ, "added 1 package")
                )
            ),
            "npm", "install", NpmProxyITCase.PROJ, "--registry",
            String.format("http://pantera-proxy:%s/%s", port, repo)
        );
        this.containers.assertPanteraContent(
            "pantera-proxy",
            "Package was not cached in proxy",
            String.format(
                "/var/pantera/data/%s/%s/-/%s-1.0.1.tgz",
                repo, NpmProxyITCase.PROJ, NpmProxyITCase.PROJ
            ),
            new IsEqual<>(tgz)
        );
    }

}
