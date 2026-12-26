/*
 * The MIT License (MIT) Copyright (c) 2020-2023 pantera.com
 * https://github.com/pantera/pantera/blob/master/LICENSE.txt
 */
package com.auto1.pantera.docker;

import com.auto1.pantera.docker.proxy.ProxyDocker;
import com.auto1.pantera.test.TestDockerClient;
import com.auto1.pantera.test.vertxmain.TestVertxMain;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;

import javax.ws.rs.core.UriBuilder;
import java.nio.file.Path;

/**
 * Integration test for {@link ProxyDocker}.
 */
@Tag("network")
final class DockerProxyIT {

    @TempDir
    Path temp;

    private TestVertxMain server;

    private TestDockerClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new TestVertxMainBuilder(temp)
                .withUser("alice", "security/users/alice.yaml")
                .withDockerProxyRepo(
                        "my-docker",
                        temp.resolve("docker_proxy_data"),
                        UriBuilder.fromUri("mcr.microsoft.com").build(),
                        UriBuilder.fromUri("registry-1.docker.io").build()
                )
                .build(TestDockerClient.INSECURE_PORTS[0]);
        client = new TestDockerClient(server.port());
        client.start();
    }

    @AfterEach
    void tearDown() {
        // The server holds a fixed port: close it even when the client did
        // not start, or every later test fails to bind.
        try {
            if (client != null) {
                client.stop();
            }
        } finally {
            if (server != null) {
                server.close();
            }
        }
    }

    @Test
    void shouldPullBlobRemote() throws Exception {
        final Image image = new Image.ForOs();
        final String img = new Image.From(
                client.host(),
                String.format("my-docker/%s", image.name()),
                image.digest(),
                image.layer()
        ).remoteByDigest();
        client.login("alice", "123")
                .pull(img);
    }

    @Test
    void shouldPullImageRemote() throws Exception {
        String image = client.host() + "/my-docker/library/alpine:3.19";
        client.login("alice", "123")
                .pull(image);
    }

    @Test
    void shouldPullImageWithListManifestRemote() throws Exception {
        String image = client.host() + "/my-docker/library/postgres:16.2";
        client.login("alice", "123")
                .pull(image);
    }

    @Test
    void refusesPush() throws Exception {
        // A proxy is read-only: it answers a push with 405 UNSUPPORTED.
        final String image = client.host() + "/my-docker/alpine:3.11";
        client.login("alice", "123")
                .pull("alpine:3.11")
                .tag("alpine:3.11", image);
        final Container.ExecResult res = client.executeAndLog("docker", "push", image)
                .orElseThrow();
        MatcherAssert.assertThat(
                "Push to a proxy was not refused",
                res.getExitCode(),
                new IsNot<>(new IsEqual<>(0))
        );
        MatcherAssert.assertThat(
                "Push was not refused as unsupported",
                res.getStderr(),
                new StringContains("unsupported")
        );
    }
}
