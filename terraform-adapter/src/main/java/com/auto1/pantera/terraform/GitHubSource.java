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
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The GitHub repository a module version comes from, read from the
 * registry's download answer: {@code git::https://github.com/<owner>/<repo>}
 * with an optional {@code //<subdirectory>} and a mandatory
 * {@code ?ref=<ref>}. Any other source is not read: a module is served only
 * from the archive of a GitHub ref, which this repository fetches from
 * codeload through its download hosts.
 *
 * <p>The reading is strict, because the owner, the repository and the ref
 * make the archive URL and the subdirectory goes into the answer: owner and
 * repository are {@code [A-Za-z0-9_.-]}, at most 100 characters, never
 * {@code .} or {@code ..}; the ref is {@code [A-Za-z0-9._/-]}, at most 255
 * characters, with no empty, {@code .} or {@code ..} segment; every segment
 * of the subdirectory is {@code [A-Za-z0-9._-]}, never {@code .} or
 * {@code ..}; the whole location is at most {@value #MAX_LOCATION}
 * characters. A {@code .git} suffix of the repository is dropped.</p>
 *
 * @param owner Owner
 * @param repo Repository
 * @param ref Branch, tag or commit; a slash separates path segments
 * @param subdir Subdirectory of the module in the repository
 * @since 2.2.21
 */
public record GitHubSource(String owner, String repo, String ref, Optional<String> subdir) {

    /**
     * Longest location read.
     */
    static final int MAX_LOCATION = 2048;

    /**
     * The one form read.
     */
    private static final Pattern FORM = Pattern.compile(
        "git::https://github\\.com/([A-Za-z0-9_.-]{1,100})/([A-Za-z0-9_.-]{1,100})"
            + "(?://([^?]*))?\\?ref=([A-Za-z0-9._/-]{1,255})"
    );

    /**
     * A segment of the subdirectory.
     */
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");

    /**
     * Characters a path segment carries as they are.
     */
    private static final String UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

    /**
     * Longest source named in a message.
     */
    private static final int MAX_NAMED = 300;

    /**
     * Read a location.
     *
     * @param location The registry's location
     * @return The repository; empty for any other source
     */
    public static Optional<GitHubSource> parse(final String location) {
        Optional<GitHubSource> res = Optional.empty();
        if (location != null && location.length() <= GitHubSource.MAX_LOCATION) {
            final Matcher matcher = GitHubSource.FORM.matcher(location);
            if (matcher.matches()) {
                final String owner = matcher.group(1);
                String repo = matcher.group(2);
                if (repo.endsWith(".git")) {
                    repo = repo.substring(0, repo.length() - ".git".length());
                }
                final String sub = matcher.group(3);
                final String ref = matcher.group(4);
                if (GitHubSource.name(owner) && GitHubSource.name(repo)
                    && GitHubSource.segments(ref, null)
                    && (sub == null || GitHubSource.segments(sub, GitHubSource.SEGMENT))) {
                    res = Optional.of(new GitHubSource(owner, repo, ref, Optional.ofNullable(sub)));
                }
            }
        }
        return res;
    }

    /**
     * Read a location of a download answer, resolved first when it is a
     * relative URL.
     *
     * @param location The registry's location
     * @param request URL of the download request at the registry
     * @return The repository; empty for any other source
     */
    public static Optional<GitHubSource> parse(final String location, final URI request) {
        return GitHubSource.parse(GitHubSource.absolute(location, request));
    }

    /**
     * A location as a client reads it: a location that starts like a
     * relative URL ({@code /}, {@code ./} or {@code ../}) is resolved against
     * the download request, as Terraform does; any other location is a
     * go-getter source and stays as it is.
     *
     * @param location The registry's location
     * @param request URL of the download request at the registry
     * @return Location
     */
    public static String absolute(final String location, final URI request) {
        String res = location;
        if (location.startsWith("/") || location.startsWith("./") || location.startsWith("../")) {
            try {
                res = request.resolve(new URI(location)).toString();
            } catch (final java.net.URISyntaxException | IllegalArgumentException err) {
                res = location;
            }
        }
        return res;
    }

    /**
     * A location as a message may name it: without its query, its fragment
     * and the user information of a URL, which may carry tokens.
     *
     * @param location Location
     * @return Text to show
     */
    public static String named(final String location) {
        String res = location;
        final int query = res.indexOf('?');
        if (query >= 0) {
            res = res.substring(0, query);
        }
        final int frag = res.indexOf('#');
        if (frag >= 0) {
            res = res.substring(0, frag);
        }
        res = res.replaceAll("://[^/@]*@", "://");
        if (res.length() > GitHubSource.MAX_NAMED) {
            res = res.substring(0, GitHubSource.MAX_NAMED) + "...";
        }
        return res;
    }

    /**
     * The archive of the ref at codeload, every part encoded as a path
     * segment; a slash of the ref stays a path separator.
     *
     * @return {@code https://codeload.github.com/<owner>/<repo>/tar.gz/<ref>}
     */
    public URI archive() {
        final StringBuilder url = new StringBuilder("https://codeload.github.com/")
            .append(GitHubSource.encoded(this.owner)).append('/')
            .append(GitHubSource.encoded(this.repo)).append("/tar.gz");
        for (final String part : this.ref.split("/", -1)) {
            url.append('/').append(GitHubSource.encoded(part));
        }
        return URI.create(url.toString());
    }

    /**
     * Whether an owner or a repository name is usable.
     *
     * @param val Name
     * @return True unless empty, {@code .} or {@code ..}
     */
    private static boolean name(final String val) {
        return !val.isEmpty() && !".".equals(val) && !"..".equals(val);
    }

    /**
     * Whether every slash-separated segment of a text is usable.
     *
     * @param text Text
     * @param allowed Pattern of a segment, null when the caller checked the
     *  characters
     * @return True when no segment is empty, {@code .} or {@code ..}
     */
    private static boolean segments(final String text, final Pattern allowed) {
        boolean res = true;
        for (final String seg : text.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)
                || allowed != null && !allowed.matcher(seg).matches()) {
                res = false;
                break;
            }
        }
        return res;
    }

    /**
     * A path segment, percent-encoded.
     *
     * @param segment Segment
     * @return Encoded segment
     */
    private static String encoded(final String segment) {
        final StringBuilder out = new StringBuilder(segment.length());
        for (final byte octet : segment.getBytes(StandardCharsets.UTF_8)) {
            final char chr = (char) (octet & 0xFF);
            if (GitHubSource.UNRESERVED.indexOf(chr) >= 0) {
                out.append(chr);
            } else {
                out.append('%').append(String.format("%02X", octet & 0xFF));
            }
        }
        return out.toString();
    }
}
