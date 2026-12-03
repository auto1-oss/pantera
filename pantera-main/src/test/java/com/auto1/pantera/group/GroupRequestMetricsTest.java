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
package com.auto1.pantera.group;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.cache.NegativeCacheConfig;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.metrics.GroupResolverMetrics;
import com.auto1.pantera.metrics.MicrometerMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code pantera.group.requests} counts a group request once, with the
 * result the group answered.
 *
 * @since 2.2.20
 */
final class GroupRequestMetricsTest {

    @BeforeAll
    static void metrics() {
        MicrometerMetrics.initialize(new SimpleMeterRegistry());
        GroupResolverMetrics.initialize(null);
    }

    @Test
    void groupRequestIsCountedOnceWithItsResult() {
        final GroupResolver resolver = new GroupResolver(
            "grp",
            List.of(
                new MemberSlice(
                    "hosted",
                    (line, headers, body) -> ResponseBuilder.notFound().completedFuture()
                )
            ),
            Collections.emptyList(),
            Optional.empty(),
            "maven",
            Set.of("hosted"),
            new NegativeCache(
                new NegativeCacheConfig(
                    Duration.ofMinutes(5), 10_000, false,
                    NegativeCacheConfig.DEFAULT_L1_MAX_SIZE,
                    NegativeCacheConfig.DEFAULT_L1_TTL,
                    NegativeCacheConfig.DEFAULT_L2_MAX_SIZE,
                    NegativeCacheConfig.DEFAULT_L2_TTL
                )
            ),
            ForkJoinPool.commonPool()
        );
        resolver.response(
            new RequestLine("GET", "/com/example/x/1.0/x-1.0.jar"), Headers.EMPTY, Content.EMPTY
        ).thenCompose(resp -> resp.body().asBytesFuture()).join();
        MatcherAssert.assertThat(
            "counted once as not found",
            GroupRequestMetricsTest.count("not_found"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "never counted as a success",
            GroupRequestMetricsTest.count("success"), new IsEqual<>(0.0)
        );
    }

    /**
     * Group requests of group {@code grp} with a result.
     * @param result Result tag
     * @return Count, 0 when the series does not exist
     */
    private static double count(final String result) {
        return MicrometerMetrics.getInstance().getRegistry()
            .find("pantera.group.requests").tag("group_name", "grp").tag("result", result)
            .counters().stream().mapToDouble(Counter::count).sum();
    }
}
