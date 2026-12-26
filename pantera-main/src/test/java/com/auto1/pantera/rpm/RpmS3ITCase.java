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
package com.auto1.pantera.rpm;

import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import org.cactoos.list.ListOf;
import org.hamcrest.core.IsEqual;
import org.hamcrest.text.StringContainsInOrder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.wait.strategy.AbstractWaitStrategy;

import java.io.IOException;

/**
 * IT case for RPM repository.
 * @since 0.12
 */
@DisabledOnOs(OS.WINDOWS)
public final class RpmS3ITCase {

    /**
     * Curl exit code when resource not retrieved and `--fail` is used, http 400+.
     */
    private static final int CURL_NOT_FOUND = 22;

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> TestDeployment.PanteraContainer.defaultDefinition()
            .withRepoConfig("rpm/my-rpm-s3.yml", "my-rpm")
            .withUser("security/users/alice.yaml", "alice")
            .withExposedPorts(8080),
        () -> new TestDeployment.ClientContainer("pantera/rpm-tests-fedora:1.0")
        .withWorkingDirectory("/w")
        .withNetworkAliases("minioc")
        .withExposedPorts(9000)
        .withClasspathResourceMapping(
            "rpm/time-1.7-45.el7.x86_64.rpm", "/w/time-1.7-45.el7.x86_64.rpm", BindMode.READ_ONLY
        )
        .waitingFor(
            new AbstractWaitStrategy() {
                @Override
                protected void waitUntilReady() {
                    // Don't wait for minIO port.
                }
            }
        )
    );

    @BeforeEach
    void setUp() throws IOException {
        this.containers.assertExec(
            "Failed to start Minio", new ContainerResultMatcher(),
            "bash", "-c", "nohup /root/bin/minio server /var/minio 2>&1|tee /tmp/minio.log &"
        );
        this.containers.assertExec(
            "Failed to wait for Minio", new ContainerResultMatcher(),
            "timeout", "30",  "sh", "-c", "until nc -z localhost 9000; do sleep 0.1; done"
        );
    }

    @ParameterizedTest
    @CsvSource({
        "8080,my-rpm,9000",
    })
    void uploadsAndInstallsThePackage(final String port, final String repo, final String s3port) throws Exception {
        this.containers.assertExec(
            "rpm must be absent in S3 before test",
            new ContainerResultMatcher(new IsEqual<>(RpmS3ITCase.CURL_NOT_FOUND)),
            "curl -f -kv http://minioc:%s/buck1/%s/time-1.7-45.el7.x86_64.rpm".formatted(s3port, repo).split(" ")
        );
        this.containers.putBinaryToClient(
            String.join(
                "\n", "[example]",
                "name=Example Repository",
                String.format("baseurl=http://pantera:%s/%s", port, repo),
                "enabled=1",
                "gpgcheck=0",
                // dnf signs in with the repository's username and password.
                "username=alice",
                "password=123"
            ).getBytes(),
            "/etc/yum.repos.d/example.repo"
        );
        this.containers.assertExec(
            "Failed to upload rpm package",
            new ContainerResultMatcher(),
            "timeout 30s curl --fail --user alice:123 http://pantera:%s/%s/time-1.7-45.el7.x86_64.rpm --upload-file /w/time-1.7-45.el7.x86_64.rpm"
                .formatted(port, repo).split(" ")
        );
        Thread.sleep(2000);
        this.containers.assertExec(
            "Failed to install time package",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContainsInOrder(new ListOf<>("time-1.7-45.el7.x86_64", "Complete!"))
            ),
            "dnf", "-y", "repository-packages", "example", "install"
        );
        this.containers.assertExec(
            "rpm must exist in S3 storage after test",
            new ContainerResultMatcher(new IsEqual<>(0)),
            "curl -f -kv http://minioc:%s/buck1/%s/time-1.7-45.el7.x86_64.rpm".formatted(s3port, repo).split(" ")
        );
    }
}
