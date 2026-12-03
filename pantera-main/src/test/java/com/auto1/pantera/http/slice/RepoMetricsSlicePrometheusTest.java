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
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.metrics.MicrometerMetrics;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.util.Arrays;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What {@link RepoMetricsSlice} records, read from a Prometheus scrape as
 * the metrics endpoint serves it. Every test uses a repository name of its
 * own, because the registry is shared by the class (one JVM per test class
 * in this module).
 *
 * @since 2.2.20
 */
final class RepoMetricsSlicePrometheusTest {

    /**
     * Registry the metrics endpoint would scrape.
     */
    private static PrometheusMeterRegistry registry;

    @BeforeAll
    static void metrics() {
        RepoMetricsSlicePrometheusTest.registry =
            new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerMetrics.initialize(RepoMetricsSlicePrometheusTest.registry);
    }

    @Test
    void perRepositoryRequestsReachPrometheus() {
        MicrometerMetrics.getInstance().recordHttpRequest("GET", "200", 5L);
        RepoMetricsSlicePrometheusTest.send(
            new RepoMetricsSlice(
                (line, headers, body) -> ResponseBuilder.ok().textBody("abc").completedFuture(),
                "maven", "maven"
            ),
            RqMethod.GET, "/maven/a.jar", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "one request of the repository, with its tags",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_requests_total", "repo_name=\"maven\"", "repo_type=\"maven\"",
                "method=\"GET\"", "status_code=\"200\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "the all-traffic series is still there, without repository tags",
            RepoMetricsSlicePrometheusTest.scrape().lines().anyMatch(
                line -> line.startsWith("pantera_http_requests_total{")
                    && !line.contains("repo_name=")
            ),
            new IsEqual<>(true)
        );
    }

    /**
     * Send one request through a slice and wait for the answer.
     * @param slice Slice
     * @param method Method
     * @param path Path
     * @param headers Request headers
     * @param body Request body
     */
    static void send(
        final Slice slice, final RqMethod method, final String path,
        final Headers headers, final Content body
    ) {
        slice.response(new RequestLine(method, path), headers, body)
            .thenCompose(resp -> resp.body().asBytesFuture())
            .join();
    }

    /**
     * Value of the first sample of a family whose labels contain all given pairs.
     * @param name Sample name
     * @param labels Label pairs as they appear in the scrape, e.g. {@code repo_name="maven"}
     * @return Value, empty when no such sample exists
     */
    static Optional<Double> value(final String name, final String... labels) {
        return RepoMetricsSlicePrometheusTest.scrape().lines()
            .filter(line -> line.startsWith(name + "{"))
            .filter(line -> Arrays.stream(labels).allMatch(line::contains))
            .findFirst()
            .map(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)));
    }

    /**
     * Scrape text.
     * @return What the metrics endpoint would answer
     */
    static String scrape() {
        return RepoMetricsSlicePrometheusTest.registry.scrape();
    }
}
