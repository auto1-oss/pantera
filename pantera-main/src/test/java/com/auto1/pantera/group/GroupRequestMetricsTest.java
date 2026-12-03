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
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.metrics.MicrometerMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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
    }

    @Test
    void groupRequestIsCountedOnceWithItsResult() {
        GroupRequestMetricsTest.ask("grp", ResponseBuilder.notFound().build());
        MatcherAssert.assertThat(
            "counted once as not found",
            GroupRequestMetricsTest.count("grp", "not_found"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "never counted as a success",
            GroupRequestMetricsTest.count("grp", "success"), new IsEqual<>(0.0)
        );
    }

    @Test
    void groupFailureIsCountedAsAnError() {
        GroupRequestMetricsTest.ask(
            "grp-failed", ResponseBuilder.from(RsStatus.INTERNAL_ERROR).build()
        );
        MatcherAssert.assertThat(
            "counted as an error",
            GroupRequestMetricsTest.count("grp-failed", "error"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "not as not found",
            GroupRequestMetricsTest.count("grp-failed", "not_found"), new IsEqual<>(0.0)
        );
    }

    @Test
    void groupRefusalIsCountedAsRefused() {
        GroupRequestMetricsTest.ask("grp-refused", ResponseBuilder.forbidden().build());
        MatcherAssert.assertThat(
            "counted as refused",
            GroupRequestMetricsTest.count("grp-refused", "refused"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "not as not found",
            GroupRequestMetricsTest.count("grp-refused", "not_found"), new IsEqual<>(0.0)
        );
    }

    /**
     * Ask a group of one hosted member that answers as given.
     * @param group Group name
     * @param answer The member's answer
     */
    private static void ask(final String group, final Response answer) {
        final GroupResolver resolver = new GroupResolver(
            group,
            List.of(
                new MemberSlice(
                    "hosted",
                    (line, headers, body) -> CompletableFuture.completedFuture(answer)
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
    }

    /**
     * Group requests of a group with a result.
     * @param group Group name
     * @param result Result tag
     * @return Count, 0 when the series does not exist
     */
    private static double count(final String group, final String result) {
        return MicrometerMetrics.getInstance().getRegistry()
            .find("pantera.group.requests").tag("group_name", group).tag("result", result)
            .counters().stream().mapToDouble(Counter::count).sum();
    }
}
