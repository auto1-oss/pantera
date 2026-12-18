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
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsAnything;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.hamcrest.text.StringContainsInOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Integration tests for Npm repository.
 * @since 0.12
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
final class NpmITCase {
    /**
     * Project name.
     */
    private static final String PROJ = "@hello/simple-npm-project";

    /**
     * Added npm project line.
     */
    private static final String ADDED_PROJ = String.format("+ %s@1.0.1", NpmITCase.PROJ);

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> TestDeployment.PanteraContainer.defaultDefinition()
            .withRepoConfig("npm/npm.yml", "my-npm")
            .withRepoConfig("npm/npm-port.yml", "my-npm-port")
            .withRepoConfig("npm/npm-port-nourl.yml", "my-npm-nourl")
            .withUser("security/users/alice.yaml", "alice")
            // The main port's canonical base: my-npm-nourl, on its own port
            // and without url:, must still link to the port it is served on.
            .withEnv("PANTERA_CLIENT_BASE_URL", "http://pantera:8080")
            .withExposedPorts(8081, 8082),
        () -> new TestDeployment.ClientContainer("node:14-alpine")
            .withWorkingDirectory("/w")
    );

    @BeforeEach
    void signIn() {
        // npm 6 keys the credentials of a registry URL without a trailing
        // slash (--registry http://pantera:8080/my-npm) on its host and port.
        final String auth = Base64.getEncoder().encodeToString(
            "alice:123".getBytes(StandardCharsets.UTF_8)
        );
        this.containers.putBinaryToClient(
            String.join(
                "\n",
                String.format("//pantera:8080/:_auth=%s", auth),
                String.format("//pantera:8081/:_auth=%s", auth),
                String.format("//pantera:8082/:_auth=%s", auth),
                ""
            ).getBytes(StandardCharsets.UTF_8),
            "/root/.npmrc"
        );
    }

    @ParameterizedTest
    @CsvSource({
        "8080,my-npm",
        "8081,my-npm-port",
        "8082,my-npm-nourl"
    })
    void npmInstall(final String port, final String repo) throws Exception {
        this.containers.putBinaryToPantera(
            new TestResource(String.format("npm/storage/%s/meta.json", NpmITCase.PROJ)).asBytes(),
            String.format("/var/pantera/data/%s/%s/meta.json", repo, NpmITCase.PROJ)
        );
        this.containers.putBinaryToPantera(
            new TestResource(
                String.format("npm/storage/%s/-/%s-1.0.1.tgz", NpmITCase.PROJ, NpmITCase.PROJ)
            ).asBytes(),
            String.format(
                "/var/pantera/data/%s/%s/-/%s-1.0.1.tgz", repo, NpmITCase.PROJ, NpmITCase.PROJ
            )
        );
        this.containers.assertExec(
            "Package was not installed",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContainsInOrder(
                    Arrays.asList(NpmITCase.ADDED_PROJ, "added 1 package")
                )
            ),
            "npm", "install", NpmITCase.PROJ, "--registry", this.repoUrl(port, repo)
        );
        this.containers.assertExec(
            "Package was installed",
            new ContainerResultMatcher(
                new IsEqual<>(0), new StringContains("@hello/simple-npm-project@1.0.1")
            ),
            "npm", "list"
        );
    }

    @ParameterizedTest
    @CsvSource({
        "8080,my-npm,http://pantera:8080/my-npm",
        "8081,my-npm-port,http://pantera:8081/my-npm",
        "8082,my-npm-nourl,http://pantera:8082/my-npm-nourl"
    })
    void npmPublish(final String port, final String repo, final String url) throws Exception {
        final String tgz = String.format("%s/-/%s-1.0.1.tgz", NpmITCase.PROJ, NpmITCase.PROJ);
        this.containers.putBinaryToClient(
            new TestResource("npm/simple-npm-project/index.js").asBytes(),
            String.format("/w/%s/index.js", NpmITCase.PROJ)
        );
        this.containers.putBinaryToClient(
            new TestResource("npm/simple-npm-project/package.json").asBytes(),
            String.format("/w/%s/package.json", NpmITCase.PROJ)
        );
        this.containers.assertExec(
            "Package was published",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContains(NpmITCase.ADDED_PROJ)
            ),
            "npm", "publish", NpmITCase.PROJ, "--registry", this.repoUrl(port, repo)
        );
        // Each version of a package is stored in its own file.
        final byte[] content = this.containers.getPanteraContent(
            String.format("/var/pantera/data/%s/%s/.versions/1.0.1.json", repo, NpmITCase.PROJ)
        );
        MatcherAssert.assertThat(
            "Stored version is incorrect",
            Json.createReader(new ByteArrayInputStream(content)).readObject()
                .getString("version"),
            new IsEqual<>("1.0.1")
        );
        this.containers.assertExec(
            "Tarball is not linked under the repository URL",
            new ContainerResultMatcher(
                new IsEqual<>(0), new StringContains(String.format("%s/%s", url, tgz))
            ),
            "npm", "view", NpmITCase.PROJ, "dist.tarball", "--registry", this.repoUrl(port, repo)
        );
        this.containers.assertPanteraContent(
            "Tarball should be added to storage",
            String.format("/var/pantera/data/%s/%s", repo, tgz),
            new IsAnything<>()
        );
    }

    private String repoUrl(final String port, final String repo) {
        return String.format("http://pantera:%s/%s", port, repo);
    }
}
