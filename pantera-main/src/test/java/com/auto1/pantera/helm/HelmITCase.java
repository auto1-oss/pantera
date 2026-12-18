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
package com.auto1.pantera.helm;

import com.auto1.pantera.test.ContainerResultMatcher;
import com.auto1.pantera.test.TestDeployment;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.BindMode;

/**
 * Integration tests for Helm repository.
 * @todo #607:60min Verify install using kubectl in docker.
 *  Now test just check that `index.yaml` was created. It would
 *  be better to verify install within `helm install`. For this,
 *  it's necessary to create a kubernetes cluster in Docker.
 * @since 0.13
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
final class HelmITCase {

    /**
     * Chart name.
     */
    private static final String CHART = "tomcat-0.4.1.tgz";

    /**
     * Test deployments.
     */
    @RegisterExtension
    final TestDeployment containers = new TestDeployment(
        () -> TestDeployment.PanteraContainer.defaultDefinition()
            .withRepoConfig("helm/my-helm.yml", "my-helm")
            .withRepoConfig("helm/my-helm-port.yml", "my-helm-port")
            .withUser("security/users/alice.yaml", "alice")
            .withExposedPorts(8081),
        () -> new TestDeployment.ClientContainer("pantera/helm-tests:1.0")
            .withWorkingDirectory("/w")
            .withCreateContainerCmdModifier(
                cmd -> cmd.withEntrypoint("/bin/sh")
                    .withCmd("-c", "while true; do sleep 300; done;")
            ).withClasspathResourceMapping(
                String.format("helm/%s", HelmITCase.CHART),
                String.format("/w/%s", HelmITCase.CHART),
                BindMode.READ_ONLY
            )
    );

    @ParameterizedTest
    @ValueSource(strings = {"http://pantera:8080/my-helm", "http://pantera:8081/my-helm-port"})
    void uploadChartAndCreateIndexYaml(final String url) throws Exception {
        this.containers.assertExec(
            "Failed to upload helm archive",
            new ContainerResultMatcher(new IsEqual<>(0)),
            "curl", "--fail", "--user", "alice:123",
            "-X", "PUT", String.format("%s/%s", url, "tomcat"),
            "--upload-file", String.format("/w/%s", HelmITCase.CHART),
            "--verbose"
        );
        this.containers.assertExec(
            "Init failed",
            new ContainerResultMatcher(new IsEqual<>(0)),
            // Helm 2 has no credentials option for the stable repository: it
            // takes them from the URL, as Go's HTTP client sends them.
            "helm", "init", "--stable-repo-url", HelmITCase.signedIn(url), "--client-only"
        );
        this.containers.assertExec(
            "Chart repository was not added",
            new ContainerResultMatcher(new IsEqual<>(0)),
            "helm", "repo", "add", "--username", "alice", "--password", "123",
            "chartrepo", url
        );
        this.containers.assertExec(
            "Repo update from chart repository failed",
            new ContainerResultMatcher(
                new IsEqual<>(0),
                new StringContains("Update Complete.")
            ),
            "helm", "repo", "update"
        );
    }

    /**
     * A ChartMuseum-style client deletes a chart version by
     * {@code DELETE /<repo>/api/charts/<name>/<version>}.
     *
     * @throws Exception On error
     */
    @Test
    void deletesAChartThroughTheChartMuseumApi() throws Exception {
        this.containers.assertExec(
            "Failed to upload helm archive",
            new ContainerResultMatcher(new IsEqual<>(0)),
            "curl", "--fail", "--user", "alice:123",
            "-X", "PUT", "http://pantera:8080/my-helm/tomcat",
            "--upload-file", String.format("/w/%s", HelmITCase.CHART)
        );
        this.containers.assertExec(
            "The chart is not served after its upload",
            new ContainerResultMatcher(new IsEqual<>(0), new StringContains("200")),
            "curl", "--silent", "--output", "/dev/null", "--write-out", "%{http_code}",
            "--user", "alice:123",
            String.format("http://pantera:8080/my-helm/tomcat/%s", HelmITCase.CHART)
        );
        this.containers.assertExec(
            "The chart version was not deleted",
            new ContainerResultMatcher(new IsEqual<>(0)),
            "curl", "--fail", "--user", "alice:123",
            "-X", "DELETE", "http://pantera:8080/my-helm/api/charts/tomcat/0.4.1"
        );
        this.containers.assertExec(
            "The chart is still served after its deletion",
            new ContainerResultMatcher(new IsEqual<>(0), new StringContains("404")),
            "curl", "--silent", "--output", "/dev/null", "--write-out", "%{http_code}",
            "--user", "alice:123",
            String.format("http://pantera:8080/my-helm/tomcat/%s", HelmITCase.CHART)
        );
    }

    /**
     * The repository URL with alice's credentials.
     *
     * @param url Repository URL
     * @return URL that signs in as alice
     */
    private static String signedIn(final String url) {
        return url.replace("http://", "http://alice:123@");
    }
}
