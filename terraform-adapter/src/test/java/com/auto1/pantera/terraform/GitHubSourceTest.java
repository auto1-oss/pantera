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
package com.auto1.pantera.terraform;

import java.net.URI;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link GitHubSource}.
 *
 * @since 2.2.21
 */
final class GitHubSourceTest {

    /**
     * URL of a module download request at the registry.
     */
    private static final URI REQUEST =
        URI.create("https://registry.example.com/v1/modules/example/net/aws/1.0.0/download");

    @Test
    void parsesRefAndSubdir() {
        MatcherAssert.assertThat(
            "owner, repository, ref and subdirectory",
            GitHubSource.parse(
                "git::https://github.com/example-org/terraform-example-net//modules/vpc?ref=v1.2.0"
            ),
            new IsEqual<>(
                Optional.of(
                    new GitHubSource(
                        "example-org", "terraform-example-net", "v1.2.0",
                        Optional.of("modules/vpc")
                    )
                )
            )
        );
        MatcherAssert.assertThat(
            "no subdirectory",
            GitHubSource.parse("git::https://github.com/example-org/terraform-example-net?ref=v1.2.0"),
            new IsEqual<>(
                Optional.of(
                    new GitHubSource(
                        "example-org", "terraform-example-net", "v1.2.0", Optional.empty()
                    )
                )
            )
        );
        MatcherAssert.assertThat(
            "the archive of the ref",
            GitHubSource.parse(
                "git::https://github.com/example-org/terraform-example-net//modules/vpc?ref=v1.2.0"
            ).map(GitHubSource::archive),
            new IsEqual<>(
                Optional.of(
                    URI.create(
                        "https://codeload.github.com/example-org/terraform-example-net/tar.gz/v1.2.0"
                    )
                )
            )
        );
    }

    @Test
    void gitSuffixDropped() {
        MatcherAssert.assertThat(
            GitHubSource.parse("git::https://github.com/example-org/net.git//sub?ref=v1").map(
                GitHubSource::archive
            ),
            new IsEqual<>(
                Optional.of(URI.create("https://codeload.github.com/example-org/net/tar.gz/v1"))
            )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "git::https://gitlab.example.com/example-org/net?ref=v1",
        "https://github.com/example-org/net?ref=v1",
        "github.com/example-org/net?ref=v1",
        "git::http://github.com/example-org/net?ref=v1",
        "git::ssh://git@github.com/example-org/net?ref=v1",
        "git::https://github.com.example.com/example-org/net?ref=v1",
        "git::https://user@github.com/example-org/net?ref=v1",
        "git::https://github.com:8443/example-org/net?ref=v1",
        "git::https://github.com/example-org/net",
        "git::https://github.com/example-org/net?ref=",
        "git::https://github.com/example-org/net?ref=v1&depth=1",
        "git::https://github.com/example-org/net?depth=1&ref=v1",
        "git::https://github.com/example-org/net?ref=v1#frag",
        "git::https://github.com/example-org?ref=v1",
        "git::https://github.com/example-org/net/extra?ref=v1",
        "git::https://github.com/example-org/net?ref=v%2F1",
        "s3::https://s3.example.com/bucket/net.zip",
        "https://example.com/net.tar.gz",
        "hg::https://github.com/example-org/net?ref=v1",
        ""
    })
    void rejectsNonGitHub(final String location) {
        MatcherAssert.assertThat(
            location, GitHubSource.parse(location), new IsEqual<>(Optional.empty())
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "git::https://github.com/../net?ref=v1",
        "git::https://github.com/./net?ref=v1",
        "git::https://github.com/example-org/..?ref=v1",
        "git::https://github.com/example-org/.?ref=v1",
        "git::https://github.com/example-org/net?ref=..",
        "git::https://github.com/example-org/net?ref=.",
        "git::https://github.com/example-org/net?ref=../x",
        "git::https://github.com/example-org/net?ref=a/../b",
        "git::https://github.com/example-org/net?ref=a/./b",
        "git::https://github.com/example-org/net?ref=a//b",
        "git::https://github.com/example-org/net?ref=/v1",
        "git::https://github.com/example-org/net?ref=v1/",
        "git::https://github.com/example-org/net//..?ref=v1",
        "git::https://github.com/example-org/net//../x?ref=v1",
        "git::https://github.com/example-org/net//a/../../x?ref=v1",
        "git::https://github.com/example-org/net//a/./b?ref=v1",
        "git::https://github.com/example-org/net//.?ref=v1",
        "git::https://github.com/example-org/net//a//b?ref=v1",
        "git::https://github.com/example-org/net//a/?ref=v1",
        "git::https://github.com/example-org/net//?ref=v1",
        "git::https://github.com/example-org/net//a%2F..?ref=v1",
        "git::https://github.com/example-org/net//a\\..?ref=v1"
    })
    void rejectsDotSegments(final String location) {
        MatcherAssert.assertThat(
            location, GitHubSource.parse(location), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void rejectsOverlongLocation() {
        final String head = "git::https://github.com/example-org/net//";
        final String tail = "?ref=v1";
        final StringBuilder sub = new StringBuilder("a");
        while (head.length() + sub.length() + tail.length() < 2048) {
            sub.append(sub.length() % 2 == 1 ? '/' : 'a');
        }
        if (sub.charAt(sub.length() - 1) == '/') {
            sub.setCharAt(sub.length() - 1, 'b');
        }
        final String longest = head + sub + tail;
        MatcherAssert.assertThat("the longest allowed", longest.length(), new IsEqual<>(2048));
        MatcherAssert.assertThat(
            "2048 characters are read",
            GitHubSource.parse(longest).isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "2049 are not",
            GitHubSource.parse(head + sub + "c" + tail), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void relativeLocationResolved() {
        MatcherAssert.assertThat(
            "a path is resolved against the download request",
            GitHubSource.absolute("./archive.tar.gz", GitHubSourceTest.REQUEST),
            new IsEqual<>(
                "https://registry.example.com/v1/modules/example/net/aws/1.0.0/archive.tar.gz"
            )
        );
        MatcherAssert.assertThat(
            "and so is an absolute path",
            GitHubSource.absolute(
                "/git::https://github.com/example-org/net?ref=v1", GitHubSourceTest.REQUEST
            ),
            new IsEqual<>("https://registry.example.com/git::https://github.com/example-org/net?ref=v1")
        );
        MatcherAssert.assertThat(
            "which then names the registry, not GitHub",
            GitHubSource.parse(
                "/git::https://github.com/example-org/net?ref=v1", GitHubSourceTest.REQUEST
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "a scheme-relative location is resolved too, and is no git source",
            GitHubSource.parse("//github.com/example-org/net?ref=v1", GitHubSourceTest.REQUEST),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "a go-getter location is not a relative URL",
            GitHubSource.parse(
                "git::https://github.com/example-org/net?ref=v1", GitHubSourceTest.REQUEST
            ),
            new IsEqual<>(
                Optional.of(new GitHubSource("example-org", "net", "v1", Optional.empty()))
            )
        );
    }

    @Test
    void refWithSlash() {
        final Optional<GitHubSource> src = GitHubSource.parse(
            "git::https://github.com/example-org/net//modules/vpc?ref=release/v1.2-rc.1"
        );
        MatcherAssert.assertThat(
            "the ref keeps its slash",
            src.map(GitHubSource::ref), new IsEqual<>(Optional.of("release/v1.2-rc.1"))
        );
        MatcherAssert.assertThat(
            "which stays a path separator in the archive URL",
            src.map(GitHubSource::archive),
            new IsEqual<>(
                Optional.of(
                    URI.create(
                        "https://codeload.github.com/example-org/net/tar.gz/release/v1.2-rc.1"
                    )
                )
            )
        );
    }
}
