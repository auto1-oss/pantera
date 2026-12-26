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

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;

/**
 * The temp file an upload is written to, created at once under the storage's
 * temp directory.
 *
 * <p>A delete removes the temp directory when it is empty ({@link
 * EmptyDirs#pruneUp}); once the file exists the directory is not empty, so a
 * delete running at the same time cannot remove it under the upload. The
 * short window between creating the directory and the file is retried. A
 * delete in that window shows up as a missing directory ({@link
 * NoSuchFileException}), as a directory that {@link Files#createDirectories}
 * found and then did not ({@link FileAlreadyExistsException}), or, on macOS,
 * as an invalid argument. Any other error, such as {@link
 * java.nio.file.AccessDeniedException}, is not a race and fails at once.</p>
 *
 * @since 2.2.21
 */
public final class TmpFile {

    /**
     * Attempts to create the file while deletes prune the temp directory.
     */
    private static final int ATTEMPTS = 10;

    /**
     * Reason of the error macOS reports for a file created in a directory
     * that is being removed.
     */
    private static final String INVALID_ARGUMENT = "Invalid argument";

    /**
     * Temp directory.
     */
    private final Path dir;

    /**
     * Ctor.
     * @param dir Temp directory, created when missing
     */
    public TmpFile(final Path dir) {
        this.dir = dir;
    }

    /**
     * Create a fresh, empty temp file.
     * @return The temp file
     * @throws IOException On a file-system error, or on the race above when
     *  it outlasts every attempt
     */
    public Path create() throws IOException {
        final Path tmp = this.dir.resolve(UUID.randomUUID().toString());
        int attempt = 0;
        while (true) {
            try {
                Files.createDirectories(this.dir);
                Files.createFile(tmp);
                return tmp;
            } catch (final FileSystemException err) {
                attempt += 1;
                if (!TmpFile.raced(err) || attempt >= TmpFile.ATTEMPTS) {
                    throw err;
                }
            }
        }
    }

    /**
     * Whether an error of {@link #create()} is a delete pruning the temp
     * directory at the same time.
     * @param err Error
     * @return True for the race
     */
    static boolean raced(final FileSystemException err) {
        return err instanceof NoSuchFileException
            || err instanceof FileAlreadyExistsException
            || FileSystemException.class.equals(err.getClass())
            && TmpFile.INVALID_ARGUMENT.equals(err.getReason());
    }
}
