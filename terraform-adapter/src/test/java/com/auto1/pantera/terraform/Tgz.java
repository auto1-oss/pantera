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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;

/**
 * A tar.gz archive built in a test, entry by entry, and the reading of one.
 *
 * @since 2.2.21
 */
final class Tgz {

    /**
     * Entries in order: the entry and its data.
     */
    private final List<Map.Entry<TarArchiveEntry, byte[]>> entries = new ArrayList<>(0);

    /**
     * The global PAX header GitHub puts first, naming the commit.
     *
     * @param commit Commit
     * @return This
     */
    Tgz pax(final String commit) {
        final TarArchiveEntry entry = new TarArchiveEntry(
            "pax_global_header", TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER
        );
        entry.addPaxHeader("comment", commit);
        this.entries.add(Map.entry(entry, new byte[0]));
        return this;
    }

    /**
     * A directory.
     *
     * @param name Name, ending with a slash
     * @return This
     */
    Tgz dir(final String name) {
        this.entries.add(Map.entry(Tgz.entry(name, TarConstants.LF_DIR), new byte[0]));
        return this;
    }

    /**
     * A file.
     *
     * @param name Name
     * @param text Content
     * @return This
     */
    Tgz file(final String name, final String text) {
        return this.file(name, text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A file.
     *
     * @param name Name
     * @param data Content
     * @return This
     */
    Tgz file(final String name, final byte[] data) {
        final TarArchiveEntry entry = Tgz.entry(name, TarConstants.LF_NORMAL);
        entry.setSize(data.length);
        entry.setMode(0100644);
        this.entries.add(Map.entry(entry, data));
        return this;
    }

    /**
     * A symbolic link.
     *
     * @param name Name
     * @param target Target
     * @return This
     */
    Tgz symlink(final String name, final String target) {
        final TarArchiveEntry entry = Tgz.entry(name, TarConstants.LF_SYMLINK);
        entry.setLinkName(target);
        this.entries.add(Map.entry(entry, new byte[0]));
        return this;
    }

    /**
     * A hard link.
     *
     * @param name Name
     * @param target Target, a path in the archive
     * @return This
     */
    Tgz hardlink(final String name, final String target) {
        final TarArchiveEntry entry = Tgz.entry(name, TarConstants.LF_LINK);
        entry.setLinkName(target);
        this.entries.add(Map.entry(entry, new byte[0]));
        return this;
    }

    /**
     * An entry of another type, without data.
     *
     * @param name Name
     * @param flag Type
     * @return This
     */
    Tgz special(final String name, final byte flag) {
        this.entries.add(Map.entry(Tgz.entry(name, flag), new byte[0]));
        return this;
    }

    /**
     * The tar.gz.
     *
     * @return Bytes
     */
    byte[] bytes() {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(out))) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (final Map.Entry<TarArchiveEntry, byte[]> item : this.entries) {
                tar.putArchiveEntry(item.getKey());
                // A global PAX header is written whole by putArchiveEntry.
                if (!item.getKey().isGlobalPaxHeader()) {
                    tar.write(item.getValue());
                    tar.closeArchiveEntry();
                }
            }
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return out.toByteArray();
    }

    /**
     * Bytes no compressor makes smaller, the same for a seed.
     *
     * @param seed Seed
     * @param size Size
     * @return Bytes
     */
    static byte[] noise(final long seed, final int size) {
        final byte[] res = new byte[size];
        new Random(seed).nextBytes(res);
        return res;
    }

    /**
     * Read a tar.gz.
     *
     * @param tgz Archive
     * @return Entries in order, each as {@code <type> <name>[ -> <link>]}, and
     *  the data of the files by name
     */
    static Read read(final byte[] tgz) {
        final List<String> names = new ArrayList<>(0);
        final Map<String, byte[]> files = new LinkedHashMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(
            new GZIPInputStream(new ByteArrayInputStream(tgz))
        )) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null;
                entry = tar.getNextEntry()) {
                if (entry.isSymbolicLink()) {
                    names.add("link " + entry.getName() + " -> " + entry.getLinkName());
                } else if (entry.isLink()) {
                    names.add("hard " + entry.getName() + " -> " + entry.getLinkName());
                } else if (entry.isDirectory()) {
                    names.add("dir " + entry.getName());
                } else {
                    names.add("file " + entry.getName());
                    files.put(entry.getName(), tar.readAllBytes());
                }
            }
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return new Read(names, files);
    }

    private static TarArchiveEntry entry(final String name, final byte flag) {
        // Kept as given: an absolute name is a test case.
        return new TarArchiveEntry(name, flag, true);
    }

    /**
     * What a tar.gz holds.
     *
     * @param names Entries in order
     * @param files Data of the files by name
     * @since 2.2.21
     */
    record Read(List<String> names, Map<String, byte[]> files) {

        /**
         * Text of a file.
         *
         * @param name Name
         * @return Text
         */
        String text(final String name) {
            return new String(this.files.get(name), StandardCharsets.UTF_8);
        }
    }
}
