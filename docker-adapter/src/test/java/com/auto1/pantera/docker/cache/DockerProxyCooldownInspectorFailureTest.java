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

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * A release date that could not be read (the image config could not be
 * fetched) is a failed lookup, not "no date": cooldown cannot check the
 * version. A date recorded later replaces the failure.
 *
 * @since 2.2.21
 */
final class DockerProxyCooldownInspectorFailureTest {

    /**
     * Image name.
     */
    private static final String IMAGE = "library/busybox";

    @Test
    void failedDateIsAFailedLookup() {
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.recordFailure(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36");
        Assertions.assertThrows(
            CompletionException.class,
            () -> inspector.releaseDate(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36")
                .join()
        );
        MatcherAssert.assertThat(
            "nothing else is failed",
            inspector.releaseDate(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.37").join(),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void overlaySeesTheFailureOfTheRepository() {
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.recordFailure(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36");
        Assertions.assertThrows(
            CompletionException.class,
            () -> inspector.overlay()
                .releaseDate(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36").join()
        );
    }

    @Test
    void recordedDateReplacesTheFailure() {
        final DockerProxyCooldownInspector inspector = new DockerProxyCooldownInspector();
        inspector.recordFailure(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36");
        final Instant date = Instant.parse("2020-02-03T04:05:06Z");
        inspector.recordRelease(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36", date);
        MatcherAssert.assertThat(
            inspector.releaseDate(DockerProxyCooldownInspectorFailureTest.IMAGE, "1.36").join(),
            new IsEqual<>(Optional.of(date))
        );
    }
}
