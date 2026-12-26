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
package com.auto1.pantera.http.log;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link FailureCause}.
 *
 * @since 2.2.21
 */
final class FailureCauseTest {

    @Test
    void emfileIsFileDescriptorsExhausted() {
        final Throwable err = new CompletionException(
            new IOException("No file descriptors available")
        );
        MatcherAssert.assertThat(
            new FailureCause(err).reason(),
            new IsEqual<>("file_descriptors_exhausted")
        );
    }

    @Test
    void tooManyOpenFilesIsFileDescriptorsExhausted() {
        MatcherAssert.assertThat(
            new FailureCause(new IOException("Too many open files")).reason(),
            new IsEqual<>("file_descriptors_exhausted")
        );
    }
}
