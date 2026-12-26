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
package com.auto1.pantera;

import com.auto1.pantera.http.misc.StorageExecutors;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link VertxMain#stop()} stops one server; the storage pools belong to the
 * process and outlive it, so a server started after it in the same JVM still
 * reads and writes.
 *
 * @since 2.2.21
 */
final class VertxMainStopTest {

    @Test
    void stopLeavesTheStoragePoolsOfTheProcess(@TempDir final Path dir) throws Exception {
        new VertxMain(dir.resolve("pantera.yml"), 0).stop();
        MatcherAssert.assertThat(
            "the read pool still takes work",
            CompletableFuture.supplyAsync(() -> "read", StorageExecutors.READ)
                .get(5, TimeUnit.SECONDS),
            new IsEqual<>("read")
        );
        MatcherAssert.assertThat(
            "the write pool still takes work",
            CompletableFuture.supplyAsync(() -> "write", StorageExecutors.WRITE)
                .get(5, TimeUnit.SECONDS),
            new IsEqual<>("write")
        );
        MatcherAssert.assertThat(
            "the list pool still takes work",
            CompletableFuture.supplyAsync(() -> "list", StorageExecutors.LIST)
                .get(5, TimeUnit.SECONDS),
            new IsEqual<>("list")
        );
    }
}
