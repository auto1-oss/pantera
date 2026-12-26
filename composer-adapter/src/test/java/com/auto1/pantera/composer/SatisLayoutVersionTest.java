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
package com.auto1.pantera.composer;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import javax.json.JsonObject;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * {@link SatisLayout} entry written for a version given by the upload query.
 */
final class SatisLayoutVersionTest {

    @Test
    void writesTheQueryVersionIntoTheStoredEntry() {
        final Storage storage = new InMemoryStorage();
        new SatisLayout(storage, Optional.empty()).addPackageVersion(
            new JsonPackage(
                ("{\"name\":\"vendor/package\","
                    + "\"dist\":{\"url\":\"http://host/a.zip\",\"type\":\"zip\"}}")
                    .getBytes(StandardCharsets.UTF_8)
            ),
            Optional.of("2.3.4")
        ).toCompletableFuture().join();
        final Key stored = storage.list(Key.ROOT).join().stream()
            .filter(key -> key.string().endsWith("vendor/package.json"))
            .findFirst().orElseThrow();
        final JsonObject entry = storage.value(stored).join().asJsonObject()
            .getJsonObject("packages").getJsonObject("vendor/package").getJsonObject("2.3.4");
        MatcherAssert.assertThat(
            "Composer v2 reads the version from the entry itself",
            entry.getString("version"),
            new IsEqual<>("2.3.4")
        );
    }
}
