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
package com.auto1.pantera.docker.cache;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * The proxy reads the release date of a tag only when the tag is fetched
 * through it. Until then its "no date" for the tag is not final: an
 * allowed verdict on it is remembered no longer than the proxy remembers
 * the tags it has seen. Once the proxy has seen the tag, "no date" is the
 * image's own answer.
 *
 * @since 2.2.21
 */
final class DockerProxyCooldownInspectorUndatedTest {

    /**
     * Image name.
     */
    private static final String IMAGE = "library/busybox";

    @Test
    void tagNotSeenYetHasNoFinalAnswer() {
        MatcherAssert.assertThat(
            new DockerProxyCooldownInspector()
                .undatedFor(DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37"),
            new IsEqual<>(Optional.of(DockerProxyCooldownInspector.SEEN))
        );
    }

    @Test
    void seenIsAnHour() {
        MatcherAssert.assertThat(
            DockerProxyCooldownInspector.SEEN, new IsEqual<>(Duration.ofHours(1))
        );
    }

    @Test
    void tagWithADateRecordedIsFinal() {
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.recordRelease(
            DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37",
            Instant.parse("2020-02-03T04:05:06Z")
        );
        MatcherAssert.assertThat(
            inspector.undatedFor(DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37"),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void tagSeenWithoutADateIsFinal() {
        // The image config was read and has no created time.
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.register(
            DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37", Optional.empty(),
            "alice", "docker", Optional.empty()
        );
        MatcherAssert.assertThat(
            inspector.undatedFor(DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37"),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void overlaySeesTheTagsTheRepositoryHasSeen() {
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.register(
            DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37", Optional.empty(),
            "alice", "docker", Optional.empty()
        );
        MatcherAssert.assertThat(
            inspector.overlay()
                .undatedFor(DockerProxyCooldownInspectorUndatedTest.IMAGE, "1.37"),
            new IsEqual<>(Optional.empty())
        );
    }
}
