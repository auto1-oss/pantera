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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.cooldown.metadata.MetadataParseException;
import com.auto1.pantera.pypi.cooldown.PypiMetadataParser;
import com.auto1.pantera.pypi.cooldown.PypiSimpleIndex;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a project page says about the versions of its project, read to judge
 * a distribution file the proxy does not hold yet: the versions it lists and
 * the release date of each, read the way the cooldown filter of the page
 * reads them ({@link PypiMetadataParser}: a version is listed when a file of
 * it is, and is as old as its earliest upload time), or why there is no page
 * to read. A file is then judged with the date the page shows the client, so
 * the page and the download never disagree about a version.
 *
 * @since 2.2.21
 */
final class ProjectPage {

    /**
     * Page of a project the upstream does not have: it lists no version.
     */
    static final ProjectPage NONE = new ProjectPage(Listing.ABSENT, Set.of(), Map.of());

    /**
     * Page that could not be obtained or read.
     */
    static final ProjectPage UNAVAILABLE =
        new ProjectPage(Listing.UNAVAILABLE, Set.of(), Map.of());

    /**
     * Parser of the page filter.
     */
    private static final PypiMetadataParser PARSER = new PypiMetadataParser();

    /**
     * What the page says about any version: {@link Listing#LISTED} for a
     * page that was read, whose versions then decide.
     */
    private final Listing state;

    /**
     * Versions the page lists.
     */
    private final Set<String> versions;

    /**
     * Release date of each version that has one.
     */
    private final Map<String, Instant> dates;

    /**
     * Ctor.
     * @param state What the page says about any version
     * @param versions Versions the page lists
     * @param dates Release date of each version that has one
     */
    private ProjectPage(
        final Listing state, final Set<String> versions, final Map<String, Instant> dates
    ) {
        this.state = state;
        this.versions = versions;
        this.dates = dates;
    }

    /**
     * Read a project page (PEP 691 JSON or PEP 503 HTML).
     * @param bytes Page
     * @return The page, {@link #UNAVAILABLE} when it cannot be read
     */
    static ProjectPage read(final byte[] bytes) {
        ProjectPage page;
        try {
            final PypiSimpleIndex index = ProjectPage.PARSER.parse(bytes);
            page = new ProjectPage(
                Listing.LISTED,
                Set.copyOf(ProjectPage.PARSER.extractVersions(index)),
                ProjectPage.PARSER.extractReleaseDates(index)
            );
        } catch (final MetadataParseException ex) {
            page = ProjectPage.UNAVAILABLE;
        }
        return page;
    }

    /**
     * Version of a distribution file, read from its name as the page filter
     * reads it.
     * @param filename File name
     * @return Version, empty when the page filter cannot read one
     */
    static Optional<String> version(final String filename) {
        return Optional.ofNullable(PypiMetadataParser.extractVersionFromFilename(filename));
    }

    /**
     * What the page says about a version.
     * @param version Version, as {@link #version(String)} reads it
     * @return Whether it is listed, and its release date
     */
    Release release(final String version) {
        final Release res;
        if (this.state != Listing.LISTED) {
            res = new Release(this.state, Optional.empty());
        } else if (this.versions.contains(version)) {
            res = new Release(Listing.LISTED, Optional.ofNullable(this.dates.get(version)));
        } else {
            res = new Release(Listing.ABSENT, Optional.empty());
        }
        return res;
    }

    /**
     * Whether a page lists a version.
     */
    enum Listing {

        /**
         * The page lists the version.
         */
        LISTED,

        /**
         * The page does not list the version, or the upstream has no page of
         * the project.
         */
        ABSENT,

        /**
         * The page could not be obtained or read.
         */
        UNAVAILABLE
    }

    /**
     * What a page says about one version.
     *
     * @param listing Whether the page lists it
     * @param date Release date, when the page lists it with one
     */
    record Release(Listing listing, Optional<Instant> date) {

        /**
         * A version judged as before this page was read: without a release
         * date, by the cooldown service alone.
         */
        static final Release UNDATED = new Release(Listing.LISTED, Optional.empty());

        /**
         * A version whose page could not be obtained or read.
         */
        static final Release UNKNOWN = new Release(Listing.UNAVAILABLE, Optional.empty());
    }
}
