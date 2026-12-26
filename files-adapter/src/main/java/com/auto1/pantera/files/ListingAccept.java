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
package com.auto1.pantera.files;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.Accept;
import java.util.Locale;

/**
 * The listing format an {@code Accept} header asks for, by exact media range
 * and q-value: {@code application/json} gets JSON, {@code text/html} gets
 * HTML, anything else (no header, {@code *}{@code /*}, {@code text/plain}, a
 * range with {@code q=0}) gets plain text. When both are acceptable the
 * higher q-value wins; on a tie HTML wins, as it did before q-values were
 * read.
 *
 * @since 2.2.21
 */
enum ListingAccept {

    /**
     * Plain text, one key per line.
     */
    TEXT,

    /**
     * JSON array of keys.
     */
    JSON,

    /**
     * HTML, rendered by the browse slice around the repository.
     */
    HTML;

    /**
     * Choose the format.
     *
     * @param headers Request headers
     * @return Format
     */
    static ListingAccept of(final Headers headers) {
        double json = 0.0;
        double html = 0.0;
        for (final String value : headers.values(Accept.NAME)) {
            for (final String range : value.split(",")) {
                final String[] parts = range.split(";");
                final String type = parts[0].trim().toLowerCase(Locale.ROOT);
                final double weight = ListingAccept.weight(parts);
                if ("application/json".equals(type)) {
                    json = Math.max(json, weight);
                } else if ("text/html".equals(type)) {
                    html = Math.max(html, weight);
                }
            }
        }
        final ListingAccept res;
        if (html > 0.0 && html >= json) {
            res = ListingAccept.HTML;
        } else if (json > 0.0) {
            res = ListingAccept.JSON;
        } else {
            res = ListingAccept.TEXT;
        }
        return res;
    }

    /**
     * The q-value of a media range: 1 when absent or not a number.
     *
     * @param parts Media range split at {@code ;}, the type first
     * @return Weight from 0 to 1
     */
    private static double weight(final String... parts) {
        double res = 1.0;
        for (int idx = 1; idx < parts.length; idx += 1) {
            final String param = parts[idx].trim().toLowerCase(Locale.ROOT);
            if (param.startsWith("q=")) {
                try {
                    final double parsed = Double.parseDouble(param.substring(2).trim());
                    res = Double.isFinite(parsed) ? Math.max(0.0, Math.min(1.0, parsed)) : 1.0;
                } catch (final NumberFormatException ex) {
                    res = 1.0;
                }
            }
        }
        return res;
    }
}
