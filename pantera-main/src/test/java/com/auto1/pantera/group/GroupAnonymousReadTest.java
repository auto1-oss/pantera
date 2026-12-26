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

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMappingBuilder;
import com.auto1.pantera.RepositorySlices;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.security.AnonymousAccessSlice;
import com.auto1.pantera.security.perms.EmptyPermissions;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.TestStoragesCache;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A group's {@code anonymous_read} decides for reads through it, through the
 * real {@link RepositorySlices} wiring and a policy that allows nobody
 * anything: the members are private, the group is flagged or not.
 *
 * @since 2.2.21
 */
final class GroupAnonymousReadTest {

    /**
     * Stored artifact path.
     */
    private static final String JAR = "com/x/1.0/x-1.0.jar";

    @Test
    void anonymousReadThroughFlaggedGroupServesPrivateMember(@TempDir final Path tmp)
        throws Exception {
        final Wiring wiring = new Wiring(tmp, true);
        MatcherAssert.assertThat(
            "the group's flag serves a read of its private member",
            wiring.serve("maven-group", RqMethod.GET, Headers.EMPTY).status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void directMemberReadStill401(@TempDir final Path tmp) throws Exception {
        final Wiring wiring = new Wiring(tmp, true);
        MatcherAssert.assertThat(
            "the member itself stays private",
            wiring.serve("maven", RqMethod.GET, Headers.EMPTY).status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void unflaggedGroupStill401(@TempDir final Path tmp) throws Exception {
        final Wiring wiring = new Wiring(tmp, false);
        MatcherAssert.assertThat(
            "a group without the flag asks for credentials",
            wiring.serve("maven-group", RqMethod.GET, Headers.EMPTY).status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void groupFlagDoesNotGrantWrite(@TempDir final Path tmp) throws Exception {
        final Wiring wiring = new Wiring(tmp, true);
        MatcherAssert.assertThat(
            "the group's read flag is no write grant",
            wiring.serve("maven-group", RqMethod.PUT, Headers.EMPTY).status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void forgedGrantFromClientDoesNotOpenPrivateMember(@TempDir final Path tmp)
        throws Exception {
        final Wiring wiring = new Wiring(tmp, true);
        final Headers forged = Headers.from(AnonymousAccessSlice.GRANT, "maven-group")
            .copy().add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true");
        MatcherAssert.assertThat(
            "a client cannot forge a group's call of the member",
            wiring.serveBehindServer("maven", forged).status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void goListThroughFlaggedGroupReachesPrivateMemberAndUnflaggedDoesNot(
        @TempDir final Path tmp
    ) throws Exception {
        final Wiring flagged = new Wiring(tmp.resolve("a"), true, "go");
        flagged.hosted.storage().save(
            new Key.From("example.com/m/@v/list"),
            new Content.From("v1.0.0\n".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Wiring plain = new Wiring(tmp.resolve("b"), false, "go");
        plain.hosted.storage().save(
            new Key.From("example.com/m/@v/list"),
            new Content.From("v1.0.0\n".getBytes(StandardCharsets.UTF_8))
        ).join();
        MatcherAssert.assertThat(
            "a flagged go-group lists its private member",
            flagged.serveAt("go-group", "/go-group/example.com/m/@v/list").status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "an unflagged go-group asks for credentials",
            plain.serveAt("go-group", "/go-group/example.com/m/@v/list").status().code(),
            new IsEqual<>(401)
        );
    }

    /**
     * {@code maven-group} over private {@code maven} and {@code maven-proxy}.
     * @since 2.2.21
     */
    private static final class Wiring {

        /**
         * Repository configs.
         */
        private final List<RepoConfig> configs = new ArrayList<>(3);

        /**
         * Slices.
         */
        private final RepositorySlices slices;

        /**
         * Hosted member.
         */
        private final RepoConfig hosted;

        Wiring(final Path tmp, final boolean flagged) {
            this(tmp, flagged, "maven");
        }

        Wiring(final Path tmp, final boolean flagged, final String family) {
            this.hosted = Wiring.repo(family, Wiring.plain(family, tmp.resolve("hosted")));
            final RepoConfig hosted = this.hosted;
            final RepoConfig proxy = Wiring.repo(
                family + "-proxy",
                Wiring.plain(family + "-proxy", tmp.resolve("proxy")).add(
                    "remotes",
                    Yaml.createYamlSequenceBuilder().add(
                        Yaml.createYamlMappingBuilder().add("url", "http://127.0.0.1:9").build()
                    ).build()
                )
            );
            YamlMappingBuilder group = Wiring.plain(family + "-group", tmp.resolve("group"));
            group = group.add(
                "members",
                Yaml.createYamlSequenceBuilder().add(family).add(family + "-proxy").build()
            );
            if (flagged) {
                group = group.add("anonymous_read", "true");
            }
            this.configs.add(Wiring.repo(family + "-group", group));
            this.configs.add(hosted);
            this.configs.add(proxy);
            hosted.storage().save(
                new Key.From(GroupAnonymousReadTest.JAR),
                new Content.From("jar".getBytes(StandardCharsets.UTF_8))
            ).join();
            this.slices = new RepositorySlices(
                new TestSettings(user -> EmptyPermissions.INSTANCE),
                new Repositories() {
                    @Override
                    public Optional<RepoConfig> config(final String name) {
                        return Wiring.this.configs.stream()
                            .filter(item -> item.name().equals(name)).findFirst();
                    }

                    @Override
                    public Collection<RepoConfig> configs() {
                        return Wiring.this.configs;
                    }
                },
                new NoTokens()
            );
        }

        Response serve(final String repo, final RqMethod method, final Headers headers)
            throws Exception {
            return this.slices.slice(new Key.From(repo), 0).response(
                new RequestLine(method, "/" + repo + "/" + GroupAnonymousReadTest.JAR),
                headers.copy(), Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        }

        Response serveAt(final String repo, final String path) throws Exception {
            return this.slices.slice(new Key.From(repo), 0).response(
                new RequestLine(RqMethod.GET, path), Headers.EMPTY.copy(), Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        }

        Response serveBehindServer(final String repo, final Headers headers) throws Exception {
            final Slice server = new EcsLoggingSlice(this.slices.slice(new Key.From(repo), 0));
            return server.response(
                new RequestLine(RqMethod.GET, "/" + repo + "/" + GroupAnonymousReadTest.JAR),
                headers.copy(), Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        }

        private static YamlMappingBuilder plain(final String type, final Path dir) {
            return Yaml.createYamlMappingBuilder()
                .add("type", type)
                .add(
                    "storage",
                    Yaml.createYamlMappingBuilder().add("type", "fs")
                        .add("path", dir.toString()).build()
                );
        }

        private static RepoConfig repo(final String name, final YamlMappingBuilder repo) {
            return RepoConfig.from(
                Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
                new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
                new Key.From(name),
                new TestStoragesCache(),
                false
            );
        }
    }

    /**
     * Token service that accepts no token.
     * @since 2.2.21
     */
    private static final class NoTokens implements Tokens {

        @Override
        public TokenAuthentication auth() {
            return token -> CompletableFuture.completedFuture(Optional.<AuthUser>empty());
        }

        @Override
        public String generate(final AuthUser user) {
            return "unused";
        }
    }
}
