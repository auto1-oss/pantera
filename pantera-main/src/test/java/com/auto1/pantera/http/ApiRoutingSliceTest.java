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
package com.auto1.pantera.http;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Test for {@link ApiRoutingSlice}.
 */
class ApiRoutingSliceTest {

    @ParameterizedTest
    @CsvSource({
        // Composer (php) API routes
        "/api/composer/php_repo,/php_repo",
        "/api/composer/php_repo/packages.json,/php_repo/packages.json",
        "/test_prefix/api/composer/php_repo,/test_prefix/php_repo",
        "/test_prefix/api/composer/php_repo/p2/vendor/pkg.json,/test_prefix/php_repo/p2/vendor/pkg.json",
        // Generic API routes with repo_type
        "/api/npm/npm_repo,/npm_repo",
        "/api/pypi/pypi_repo/simple,/pypi_repo/simple",
        "/test_prefix/api/docker/docker_repo,/test_prefix/docker_repo",
        "/prefix/api/helm/helm_repo/index.yaml,/prefix/helm_repo/index.yaml",
        // Generic API routes without repo_type
        "/api/my_repo/some/path,/my_repo/some/path",
        "/test_prefix/api/maven/path/to/artifact,/test_prefix/maven/path/to/artifact",
        // Direct routes (should pass through unchanged)
        "/my_repo,/my_repo",
        "/my_repo/path,/my_repo/path",
        "/test_prefix/my_repo,/test_prefix/my_repo",
        "/test_prefix/my_repo/path,/test_prefix/my_repo/path"
    })
    void shouldRewriteApiPaths(final String input, final String expected) {
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, input),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "Path should be rewritten correctly",
            captured.get(),
            Matchers.equalTo(expected)
        );
    }

    @Test
    void shouldPreserveQueryParameters() {
        final AtomicReference<URI> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri());
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, "/api/composer/php_repo/packages.json?param=value"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "Path should be rewritten",
            captured.get().getPath(),
            Matchers.equalTo("/php_repo/packages.json")
        );
        MatcherAssert.assertThat(
            "Query should be preserved",
            captured.get().getQuery(),
            Matchers.equalTo("param=value")
        );
    }

    @Test
    void shouldHandleRootApiPath() {
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, "/api/npm/my_npm"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "Root API path should be rewritten",
            captured.get(),
            Matchers.equalTo("/my_npm")
        );
    }

    @Test
    void shouldPassThroughNonApiPaths() {
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, "/direct/repo/path"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "Non-API paths should pass through unchanged",
            captured.get(),
            Matchers.equalTo("/direct/repo/path")
        );
    }

    /**
     * {@code X-Original-Path} is an internal signal {@code SliceByPath}
     * trusts to derive the client-facing base URL used in {@code
     * dist.tarball} links. Before this fix, {@link ApiRoutingSlice} only
     * ever appended its own value with plain {@code Headers.add}, so a
     * client-forged copy would still be present — and read first, since
     * {@code Headers.values} preserves insertion order and the forged entry
     * arrived before the slice's own. Any inbound copy must be discarded so
     * only the slice's own, authoritative value survives.
     */
    @Test
    void clientSuppliedOriginalPathIsDiscardedBeforeRewriting() {
        final AtomicReference<Headers> captured = new AtomicReference<>();
        final Headers inbound = new Headers()
            .add(ClientBaseUrl.ORIGINAL_PATH, "/evil/forged/path")
            .add("Host", "reg.example.com");
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(headers);
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, "/api/npm/npm_repo"),
            inbound,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            captured.get().values(ClientBaseUrl.ORIGINAL_PATH),
            new IsEqual<>(List.of("/api/npm/npm_repo"))
        );
    }

    /**
     * Same forged-header risk as above, but for a request that does not
     * match the {@code /api/} pattern at all: {@link ApiRoutingSlice} passed
     * such requests through untouched, so a client-forged
     * {@code X-Original-Path} would reach {@code SliceByPath} verbatim.
     */
    @Test
    void clientSuppliedOriginalPathIsDiscardedOnDirectPassThrough() {
        final AtomicReference<Headers> captured = new AtomicReference<>();
        final Headers inbound = new Headers()
            .add(ClientBaseUrl.ORIGINAL_PATH, "/evil/forged/path");
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(headers);
                return ResponseBuilder.ok().completedFuture();
            }
        ).response(
            new RequestLine(RqMethod.GET, "/direct/repo/path"),
            inbound,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            captured.get().values(ClientBaseUrl.ORIGINAL_PATH),
            new IsEqual<>(List.of())
        );
    }

    /**
     * When repo registry is available and segments[1] is NOT a known repo,
     * the first segment should be treated as repo_name, not repo_type.
     * This handles: /api/npm/@scope%2fpkg -> /npm/@scope/pkg
     * and: /api/npm/some-package -> /npm/some-package
     */
    @ParameterizedTest
    @CsvSource({
        // Scoped npm package: npm is repo name, @ayd%2fnpm-proxy-test is path
        "/api/npm/@ayd%2fnpm-proxy-test,/npm/@ayd/npm-proxy-test",
        // Non-scoped package: npm is repo name, some-package is path
        "/api/npm/some-package,/npm/some-package",
        // With prefix
        "/test_prefix/api/npm/@ayd%2fnpm-proxy-test,/test_prefix/npm/@ayd/npm-proxy-test",
        "/test_prefix/api/npm/some-package,/test_prefix/npm/some-package",
        // repo_type + repo_name still works when repo name exists in registry
        "/api/npm/npm/some-package,/npm/some-package",
        "/test_prefix/api/npm/npm/@ayd%2fnpm-proxy-test,/test_prefix/npm/@ayd/npm-proxy-test"
    })
    void shouldDisambiguateWithRepoRegistry(final String input, final String expected) {
        // Registry knows about repo "npm" but NOT "some-package" or "@ayd..."
        final Set<String> knownRepos = Set.of("npm");
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            },
            knownRepos::contains
        ).response(
            new RequestLine(RqMethod.PUT, input),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "Path should be rewritten correctly with repo registry",
            captured.get(),
            Matchers.equalTo(expected)
        );
    }

    /**
     * A repository whose own API lives under {@code /api} (gem:
     * {@code /api/v1/gems}, {@code /api/v1/dependencies}) is reached by its
     * name in front of it; that name is not a global prefix.
     */
    @ParameterizedTest
    @CsvSource({
        "/my-gem/api/v1/gems,/my-gem/api/v1/gems",
        "/my-gem/api/v1/dependencies,/my-gem/api/v1/dependencies",
        // A global prefix in front of /api/<repo> is still rewritten
        "/test_prefix/api/npm/some-package,/test_prefix/npm/some-package",
        "/test_prefix/api/my-gem/api/v1/gems,/test_prefix/my-gem/api/v1/gems"
    })
    void leavesTheApiOfARepositoryNamedInFront(final String input, final String expected) {
        final Set<String> known = Set.of("npm", "my-gem");
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            },
            known::contains,
            "my-gem"::equals
        ).response(
            new RequestLine(RqMethod.POST, input),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(captured.get(), Matchers.equalTo(expected));
    }

    /**
     * A repository named in front of {@code /api} whose type has no API of
     * its own under {@code /api} loses the {@code /api} segment, as in
     * 2.2.20: a ChartMuseum-style Helm delete and a Hex client whose
     * {@code HEX_API_URL} ends in {@code /api}.
     */
    @ParameterizedTest
    @CsvSource({
        "DELETE,/my-helm/api/charts/tomcat/0.4.1,/my-helm/charts/tomcat/0.4.1",
        "POST,/my-hex/api/packages/decimal/releases,/my-hex/packages/decimal/releases",
        "GET,/my-hex/api/packages/decimal,/my-hex/packages/decimal"
    })
    void dropsTheApiSegmentOfOtherRepositoryTypes(
        final String method, final String input, final String expected
    ) {
        final Set<String> known = Set.of("my-helm", "my-hex");
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            },
            known::contains
        ).response(
            new RequestLine(RqMethod.valueOf(method), input),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(captured.get(), Matchers.equalTo(expected));
    }

    /**
     * With the repository registry, the type of the repository named in
     * front of {@code /api} decides: a gem repository keeps its API path,
     * a Helm repository loses the {@code /api} segment.
     */
    @ParameterizedTest
    @CsvSource({
        "gem,/my-repo/api/v1/gems,/my-repo/api/v1/gems",
        "gem-group,/my-repo/api/v1/dependencies,/my-repo/api/v1/dependencies",
        "helm,/my-repo/api/charts/tomcat/0.4.1,/my-repo/charts/tomcat/0.4.1",
        "hexpm,/my-repo/api/packages/decimal/releases,/my-repo/packages/decimal/releases"
    })
    void theRepositoryTypeDecidesWhetherApiStays(
        final String type, final String input, final String expected
    ) {
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo", Yaml.createYamlMappingBuilder().add("type", type).build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("my-repo"),
            new StoragesCache(),
            false
        );
        final AtomicReference<String> captured = new AtomicReference<>();
        new ApiRoutingSlice(
            (line, headers, body) -> {
                captured.set(line.uri().getPath());
                return ResponseBuilder.ok().completedFuture();
            },
            new Repositories() {
                @Override
                public Optional<RepoConfig> config(final String name) {
                    return "my-repo".equals(name) ? Optional.of(cfg) : Optional.empty();
                }

                @Override
                public Collection<RepoConfig> configs() {
                    return List.of(cfg);
                }
            }
        ).response(
            new RequestLine(RqMethod.POST, input),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(captured.get(), Matchers.equalTo(expected));
    }
}
