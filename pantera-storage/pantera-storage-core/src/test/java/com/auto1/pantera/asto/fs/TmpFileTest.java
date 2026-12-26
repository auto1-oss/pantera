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
package com.auto1.pantera.asto.fs;

import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Test case for {@link TmpFile}: only a delete pruning the temp directory at
 * the same time is retried.
 *
 * @since 2.2.21
 */
final class TmpFileTest {

    @TempDir
    private Path temp;

    @Test
    void createsAnEmptyFileInAMissingDirectory() throws Exception {
        final Path dir = this.temp.resolve(".tmp");
        final Path file = new TmpFile(dir).create();
        MatcherAssert.assertThat(
            "the file is in the temp directory", file.getParent(), new IsEqual<>(dir)
        );
        MatcherAssert.assertThat(
            "the file exists and is empty", Files.size(file), new IsEqual<>(0L)
        );
    }

    @Test
    void retriesTheRaceWithADelete() {
        MatcherAssert.assertThat(
            "a directory deleted before the file is created",
            TmpFile.raced(new NoSuchFileException("/s/.tmp/a")), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a directory found and then deleted by createDirectories",
            TmpFile.raced(new FileAlreadyExistsException("/s/.tmp")), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a file created in a directory being deleted, on macOS",
            TmpFile.raced(new FileSystemException("/s/.tmp/a", null, "Invalid argument")),
            new IsEqual<>(true)
        );
    }

    @Test
    void doesNotRetryOtherErrors() {
        MatcherAssert.assertThat(
            "access denied",
            TmpFile.raced(new AccessDeniedException("/s/.tmp")), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "an I/O error",
            TmpFile.raced(new FileSystemException("/s/.tmp/a", null, "Input/output error")),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "another kind of file-system error with the same reason",
            TmpFile.raced(new NotDirectoryException("/s/.tmp")), new IsEqual<>(false)
        );
    }
}
