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
package com.auto1.pantera.conan;

import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import java.io.IOException;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * Integration tests for Conan repository.
 * @since 0.23
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
public final class ConanITCase {
    /**
     * Path prefix to conan repository test data in java resources.
     */
    private static final String SRV_RES_PREFIX = "conan/conan_server/data";

    /**
     * Path prefix for conan repository test data in pantera container repo.
     */
    private static final String SRV_REPO_PREFIX = "/var/pantera/data/my-conan";

    /**
     * Conan server zlib package files list for integration tests.
     */
    private static final String[] CONAN_TEST_PKG = {
        "zlib/1.2.13/_/_/0/package/dfbe50feef7f3c6223a476cd5aeadb687084a646/0/conaninfo.txt",
        "zlib/1.2.13/_/_/0/package/dfbe50feef7f3c6223a476cd5aeadb687084a646/0/conan_package.tgz",
        "zlib/1.2.13/_/_/0/package/dfbe50feef7f3c6223a476cd5aeadb687084a646/0/conanmanifest.txt",
        "zlib/1.2.13/_/_/0/package/dfbe50feef7f3c6223a476cd5aeadb687084a646/revisions.txt",
        "zlib/1.2.13/_/_/0/export/conan_export.tgz",
        "zlib/1.2.13/_/_/0/export/conanfile.py",
        "zlib/1.2.13/_/_/0/export/conanmanifest.txt",
        "zlib/1.2.13/_/_/0/export/conan_sources.tgz",
        "zlib/1.2.13/_/_/revisions.txt",
    };

    /**
     * Conan client test container.
     */
    private TestDeployment.ClientContainer client;

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> TestDeployment.PanteraContainer.defaultDefinition()
            .withUser("security/users/alice.yaml", "alice")
            .withRepoConfig("conan/conan.yml", "my-conan")
            .withExposedPorts(9301),
        () -> {
            this.client = ConanITCase.prepareClientContainer();
            return this.client;
        }

    );

    @BeforeEach
    void init() throws IOException, InterruptedException {
        this.client.execInContainer(
            "conan remote add conan-test http://pantera:9301 False --force".split(" ")
        );
    }

    @Test
    public void incorrectPortFailTest() throws IOException {
        for (final String file : ConanITCase.CONAN_TEST_PKG) {
            this.containers.putResourceToPantera(
                String.join("/", ConanITCase.SRV_RES_PREFIX, file),
                String.join("/", ConanITCase.SRV_REPO_PREFIX, file)
            );
        }
        this.containers.assertExec(
            "rm cache failed", new ContainerResultMatcher(),
            "rm -rf /root/.conan/data".split(" ")
        );
        this.containers.assertExec(
            "Conan remote add failed", new ContainerResultMatcher(),
            "conan remote add -f conan-test http://pantera:9300 False".split(" ")
        );
        this.containers.assertExec(
            "Conan remote add failed", new ContainerResultMatcher(
                new IsNot<>(new IsEqual<>(ContainerResultMatcher.SUCCESS))
            ),
            "conan install zlib/1.2.13@ -r conan-test -b -pr:b=default".split(" ")
        );
    }

    @Test
    public void incorrectPkgFailTest() throws IOException {
        for (final String file : ConanITCase.CONAN_TEST_PKG) {
            this.containers.putResourceToPantera(
                String.join("/", ConanITCase.SRV_RES_PREFIX, file),
                String.join("/", ConanITCase.SRV_REPO_PREFIX, file)
            );
        }
        this.containers.assertExec(
            "Conan install must fail", new ContainerResultMatcher(
                new IsNot<>(new IsEqual<>(ContainerResultMatcher.SUCCESS))
            ),
            "conan install zlib/1.2.11@ -r conan-test -b -pr:b=default".split(" ")
        );
    }

    @Test
    public void installFromPantera() throws IOException {
        for (final String file : ConanITCase.CONAN_TEST_PKG) {
            this.containers.putResourceToPantera(
                String.join("/", ConanITCase.SRV_RES_PREFIX, file),
                String.join("/", ConanITCase.SRV_REPO_PREFIX, file)
            );
        }
        this.containers.assertExec(
            "Conan install failed", new ContainerResultMatcher(),
            "conan install zlib/1.2.13@ -r conan-test".split(" ")
        );
    }

    @Test
    public void uploadToPantera() throws IOException {
        this.containers.assertExec(
            "Conan install failed", new ContainerResultMatcher(),
            "conan install zlib/1.2.13@ -r conancenter".split(" ")
        );
        this.containers.assertExec(
            "Conan upload failed", new ContainerResultMatcher(),
            "conan upload zlib/1.2.13@ -r conan-test --all".split(" ")
        );
    }

    @Test
    public void uploadFailtest() throws IOException {
        this.containers.assertExec(
            "rm cache failed", new ContainerResultMatcher(),
            "rm -rf /root/.conan/data".split(" ")
        );
        this.containers.assertExec(
            "Conan upload must fail", new ContainerResultMatcher(
                new IsNot<>(new IsEqual<>(ContainerResultMatcher.SUCCESS))
            ),
            "conan upload zlib/1.2.13@ -r conan-test --all".split(" ")
        );
    }

    @Test
    void testPackageReupload() throws IOException, InterruptedException {
        this.containers.assertExec(
            "Conan install (conancenter) failed", new ContainerResultMatcher(),
            "conan install zlib/1.2.13@ -r conancenter".split(" ")
        );
        this.containers.assertExec(
            "Conan upload failed", new ContainerResultMatcher(),
            "conan upload zlib/1.2.13@ -r conan-test --all".split(" ")
        );
        this.containers.assertExec(
            "rm cache failed", new ContainerResultMatcher(),
            "rm -rf /root/.conan/data".split(" ")
        );
        this.containers.assertExec(
            "Conan install (conan-test) failed", new ContainerResultMatcher(),
            "conan install zlib/1.2.13@ -r conan-test".split(" ")
        );
    }

    /**
     * Prepares base docker image instance for tests.
     *
     * @return ImageFromDockerfile of testcontainers.
     */
    private static TestDeployment.ClientContainer prepareClientContainer() {
        // Conan 1 signs in to a remote with the credentials of these
        // variables: alice, the user of the deployment.
        return new TestDeployment.ClientContainer("pantera/conan-tests:1.0")
            .withEnv("CONAN_LOGIN_USERNAME", "alice")
            .withEnv("CONAN_PASSWORD", "123")
            .withCommand("tail", "-f", "/dev/null")
            .withReuse(true);
    }
}
