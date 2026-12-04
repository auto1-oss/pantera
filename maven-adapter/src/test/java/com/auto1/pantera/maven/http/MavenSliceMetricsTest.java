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
package com.auto1.pantera.maven.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.ContentLength;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.metrics.MicrometerMetrics;
import com.auto1.pantera.metrics.PanteraMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The hosted Maven slices leave download and upload counting to the
 * repository wrapper ({@code RepoMetricsSlice}), which counts every format
 * once: when the adapter counted as well, a Maven download counted twice and
 * an upload three times.
 *
 * @since 2.2.20
 */
final class MavenSliceMetricsTest {

    @BeforeAll
    static void metrics() {
        MicrometerMetrics.initialize(new SimpleMeterRegistry());
        PanteraMetrics.initialize(null);
    }

    @Test
    void hostedDownloadIsNotCountedByTheAdapter() {
        final InMemoryStorage storage = new InMemoryStorage();
        storage.save(
            new Key.From("com/example/lib/1.0/lib-1.0.jar"),
            new Content.From("jar".getBytes(StandardCharsets.UTF_8))
        ).join();
        final double before = MavenSliceMetricsTest.count("pantera.artifact.downloads");
        new LocalMavenSlice(storage, "maven").response(
            new RequestLine(RqMethod.GET, "/com/example/lib/1.0/lib-1.0.jar"),
            Headers.EMPTY, Content.EMPTY
        ).thenCompose(resp -> resp.body().asBytesFuture()).join();
        MatcherAssert.assertThat(
            MavenSliceMetricsTest.count("pantera.artifact.downloads") - before,
            new IsEqual<>(0.0)
        );
    }

    @Test
    void hostedUploadIsNotCountedByTheAdapter() {
        final byte[] data = "jar content".getBytes(StandardCharsets.UTF_8);
        final double before = MavenSliceMetricsTest.count("pantera.artifact.uploads");
        new UploadSlice(new InMemoryStorage()).response(
            new RequestLine(RqMethod.PUT, "/com/example/lib/1.0/lib-1.0.jar"),
            Headers.from(new ContentLength(data.length)), new Content.From(data)
        ).thenCompose(resp -> resp.body().asBytesFuture()).join();
        MatcherAssert.assertThat(
            MavenSliceMetricsTest.count("pantera.artifact.uploads") - before,
            new IsEqual<>(0.0)
        );
    }

    /**
     * Sum of a counter over all its tag combinations.
     * @param name Meter name
     * @return Count
     */
    private static double count(final String name) {
        return MicrometerMetrics.getInstance().getRegistry().find(name).counters()
            .stream().mapToDouble(Counter::count).sum();
    }
}
