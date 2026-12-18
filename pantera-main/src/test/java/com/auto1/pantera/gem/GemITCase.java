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
package com.auto1.pantera.gem;

import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.cactoos.list.ListOf;
import org.hamcrest.core.IsEqual;
import org.hamcrest.text.StringContainsInOrder;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.BindMode;

/**
 * Integration tests for Gem repository.
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
final class GemITCase {

    /**
     * Rails gem.
     */
    private static final String RAILS = "rails-6.0.2.2.gem";

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> TestDeployment.PanteraContainer.defaultDefinition()
            .withRepoConfig("gem/gem.yml", "my-gem")
            .withRepoConfig("gem/gem-port.yml", "my-gem-port")
            .withUser("security/users/alice.yaml", "alice")
            .withExposedPorts(8081),
        () -> new TestDeployment.ClientContainer("ruby:2.7.2")
            .withWorkingDirectory("/w")
            .withClasspathResourceMapping(
                "gem/rails-6.0.2.2.gem", "/w/rails-6.0.2.2.gem", BindMode.READ_ONLY
            )
    );

    @ParameterizedTest
    @CsvSource({
        "8080,my-gem",
        "8081,my-gem-port"
    })
    void gemPushAndInstallWorks(final String port, final String repo) throws IOException {
        this.containers.assertExec(
            "Packages was not pushed",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContainsInOrder(
                    new ListOf<>(
                        String.format("POST http://pantera:%s/%s/api/v1/gems", port, repo),
                        "201 Created"
                    )
                )
            ),
            // gem push sends the key verbatim as the Authorization header: a
            // Basic credential, as the user guide says.
            "env", String.format(
                "GEM_HOST_API_KEY=Basic %s",
                new String(Base64.getEncoder().encode("alice:123".getBytes(StandardCharsets.UTF_8)))
            ),
            "gem", "push", "-v", "/w/rails-6.0.2.2.gem", "--host",
            String.format("http://pantera:%s/%s", port, repo)
        );
        this.containers.assertPanteraContent(
            "Package was not added to storage",
            String.format("/var/pantera/data/%s/gems/%s", repo, GemITCase.RAILS),
            new IsEqual<>(new TestResource(String.format("gem/%s", GemITCase.RAILS)).asBytes())
        );
        this.containers.assertExec(
            "rubygems.org was not removed from sources",
            new ContainerResultMatcher(),
            "gem", "sources", "--remove", "https://rubygems.org/"
        );
        this.containers.assertExec(
            "Package was not installed",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContainsInOrder(
                    new ListOf<>(
                        String.format(
                            "pantera:%s/%s/quick/Marshal.4.8/%sspec.rz",
                            port, repo, GemITCase.RAILS
                        ),
                        "200 OK",
                        "Successfully installed rails-6.0.2.2",
                        "1 gem installed"
                    )
                )
            ),
            "gem", "install", GemITCase.RAILS,
            "--source", String.format("http://alice:123@pantera:%s/%s", port, repo),
            "--ignore-dependencies", "-V"
        );
    }

}
