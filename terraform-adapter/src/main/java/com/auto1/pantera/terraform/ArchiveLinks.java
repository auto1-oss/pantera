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

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The links of an archive, checked as each one is read, before its header
 * is written: no link may lead out of the archive once unpacked.
 *
 * <ul>
 *   <li>No entry is written through a symbolic link read before it: the
 *   path of its directory must not pass through one. And no symbolic link
 *   takes the place of a directory that has entries already. A link
 *   written through another link lands elsewhere on disk than its path
 *   says ({@code d -> .}, then {@code d/e} is {@code e}), so the checks
 *   below could not judge it.</li>
 *   <li>A symbolic link's target must not be empty, absolute (from the root
 *   or a drive), have a backslash or a segment of dots and spaces only
 *   other than {@code .} and {@code ..}, and must stay in the archive when
 *   resolved from the link's directory.</li>
 *   <li>A {@code ..} must not come after a symbolic link, on the walk from
 *   the root to the link and on through its target: it would resolve from
 *   where that other link points. Links read later count too: a link is
 *   refused where an earlier walk climbed back up through its path.</li>
 *   <li>A hard link must not point through or at a symbolic link, read
 *   before or after it.</li>
 * </ul>
 *
 * <p>Paths are compared folded, as a file system that ignores case or
 * normalisation compares them: Unicode NFC, case folded, trailing dots and
 * spaces dropped. So {@code D} and {@code d} are one path, and folding can
 * only refuse more. The directories of every entry are kept, as a tree: at
 * most {@value #MAX_NODES} paths, and {@value #MAX_TEXT} characters of link
 * names and targets.</p>
 *
 * @since 2.2.21
 */
final class ArchiveLinks {

    /**
     * Most paths kept.
     */
    static final int MAX_NODES = 200_000;

    /**
     * Most characters of link names and targets.
     */
    static final int MAX_TEXT = 1024 * 1024;

    /**
     * Parent directory.
     */
    private static final String UP = "..";

    /**
     * The paths seen, folded.
     */
    private final Node root = new Node();

    /**
     * Paths kept.
     */
    private int nodes;

    /**
     * Characters of link names and targets.
     */
    private long text;

    /**
     * Check a symbolic link.
     *
     * @param name Its path, without the top directory
     * @param target Its target
     * @throws StripTopDirectory.Refused When it may lead out of the archive
     */
    void symlink(final String name, final String target) throws StripTopDirectory.Refused {
        this.entry(name);
        if (target.isEmpty() || target.indexOf('\\') >= 0 || ArchiveLinks.absolute(target)) {
            throw ArchiveLinks.refused("the link %s points at %s", name, target);
        }
        if (ArchiveLinks.ambiguous(target)) {
            throw ArchiveLinks.refused(
                "the link %s has an ambiguous segment in its target: %s", name, target
            );
        }
        this.counted(name, target);
        final List<String> path = ArchiveLinks.segments(name);
        Node node = this.root;
        for (final String seg : path) {
            node = this.child(node, seg);
        }
        if (node.climbed != null) {
            throw ArchiveLinks.refused(
                "the link %s makes the link %s point outside the archive through another link",
                name, node.climbed
            );
        }
        if (node.hard != null) {
            throw ArchiveLinks.refused(
                "the link %s makes the hard link %s point through or at a symbolic link",
                name, node.hard
            );
        }
        if (node.below != null) {
            throw ArchiveLinks.refused(
                "the link %s takes the place of a directory that has entries, such as %s",
                name, node.below
            );
        }
        node.link = name;
        final List<String> walk = new ArrayList<>(path.subList(0, path.size() - 1));
        walk.addAll(ArchiveLinks.segments(target));
        this.walked(name, target, walk);
    }

    /**
     * Check a hard link.
     *
     * @param name Its path, without the top directory
     * @param target Its target, a path without the top directory and without
     *  a {@code ..} segment
     * @throws StripTopDirectory.Refused When it points through or at a
     *  symbolic link
     */
    void hardlink(final String name, final String target) throws StripTopDirectory.Refused {
        this.entry(name);
        if (ArchiveLinks.ambiguous(target)) {
            throw ArchiveLinks.refused(
                "the hard link %s has an ambiguous segment in its target: %s", name, target
            );
        }
        this.counted(name, target);
        Node node = this.root;
        for (final String seg : ArchiveLinks.segments(target)) {
            node = this.child(node, seg);
            if (node.link != null) {
                throw ArchiveLinks.refused(
                    "the hard link %s points through or at a symbolic link: %s", name, target
                );
            }
            if (node.hard == null) {
                node.hard = name;
            }
        }
    }

    /**
     * Check an entry of any kind: the path of its directory must not pass
     * through a symbolic link. Its directories are kept, so that no link
     * takes their place later.
     *
     * @param name Its path, without the top directory
     * @throws StripTopDirectory.Refused When it is written through a link
     */
    void entry(final String name) throws StripTopDirectory.Refused {
        final List<String> path = ArchiveLinks.segments(name);
        Node node = this.root;
        for (int idx = 0; idx < path.size() - 1; idx += 1) {
            node = this.child(node, path.get(idx));
            if (node.link != null) {
                throw ArchiveLinks.refused(
                    "the entry %s is written through the link %s", name, node.link
                );
            }
            if (node.below == null) {
                node.below = name;
            }
        }
    }

    /**
     * Whether a path has a segment of dots and spaces only, other than
     * {@code .} and {@code ..}: some file systems drop trailing dots and
     * spaces, so it would be read as another segment.
     *
     * @param path Path
     * @return True when it has
     */
    static boolean ambiguous(final String path) {
        boolean res = false;
        for (final String seg : path.split("/", -1)) {
            if (!seg.isEmpty() && !".".equals(seg) && !ArchiveLinks.UP.equals(seg)
                && seg.chars().allMatch(chr -> chr == '.' || chr == ' ')) {
                res = true;
                break;
            }
        }
        return res;
    }

    /**
     * The segments of a path that name something: no empty or {@code .}
     * segment.
     *
     * @param path Path
     * @return Segments
     */
    static List<String> segments(final String path) {
        final List<String> res = new ArrayList<>(0);
        for (final String seg : path.split("/", -1)) {
            if (!seg.isEmpty() && !".".equals(seg)) {
                res.add(seg);
            }
        }
        return res;
    }

    /**
     * A segment as a file system that ignores case or normalisation reads
     * it.
     *
     * @param seg Segment
     * @return Folded segment
     */
    static String fold(final String seg) {
        final String cased = Normalizer.normalize(
            Normalizer.normalize(seg, Normalizer.Form.NFC)
                .toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT),
            Normalizer.Form.NFC
        );
        int end = cased.length();
        while (end > 0 && (cased.charAt(end - 1) == '.' || cased.charAt(end - 1) == ' ')) {
            end -= 1;
        }
        return cased.substring(0, end);
    }

    /**
     * Walk from the root to a link and on through its target.
     *
     * @param name The link
     * @param target Its target
     * @param walk Segments of the walk, none empty or {@code .}
     * @throws StripTopDirectory.Refused When the walk leaves the archive
     */
    private void walked(final String name, final String target, final List<String> walk)
        throws StripTopDirectory.Refused {
        final int last = walk.lastIndexOf(ArchiveLinks.UP);
        final List<Node> path = new ArrayList<>(walk.size());
        Node node = this.root;
        boolean linked = false;
        for (int idx = 0; idx < walk.size(); idx += 1) {
            final String seg = walk.get(idx);
            if (ArchiveLinks.UP.equals(seg)) {
                if (path.isEmpty()) {
                    throw ArchiveLinks.refused(
                        "the link %s points outside the archive: %s", name, target
                    );
                }
                if (linked) {
                    throw ArchiveLinks.refused(
                        "the link %s points outside the archive through another link: %s",
                        name, target
                    );
                }
                node = path.remove(path.size() - 1);
            } else {
                path.add(node);
                if (idx < last) {
                    // A later link here would make this walk climb through it.
                    node = this.child(node, seg);
                    if (node.climbed == null) {
                        node.climbed = name;
                    }
                } else if (node != null) {
                    node = node.child(ArchiveLinks.fold(seg));
                }
                linked = linked || node != null && node.link != null;
            }
        }
    }

    /**
     * A child of a path, made when it is new.
     *
     * @param node Path
     * @param seg Segment
     * @return Child
     * @throws StripTopDirectory.Refused When too many paths are kept
     */
    private Node child(final Node node, final String seg) throws StripTopDirectory.Refused {
        final String key = ArchiveLinks.fold(seg);
        Node res = node.child(key);
        if (res == null) {
            this.nodes += 1;
            if (this.nodes > ArchiveLinks.MAX_NODES) {
                throw new StripTopDirectory.Refused("its directories and links are too many");
            }
            res = new Node();
            node.put(key, res);
        }
        return res;
    }

    /**
     * Count the text of a link.
     *
     * @param name Name
     * @param target Target
     * @throws StripTopDirectory.Refused When too much is kept
     */
    private void counted(final String name, final String target)
        throws StripTopDirectory.Refused {
        this.text += name.length() + target.length();
        if (this.text > ArchiveLinks.MAX_TEXT) {
            throw new StripTopDirectory.Refused("its links are too many or too long");
        }
    }

    /**
     * Whether a link target is absolute: from the root, or with a drive.
     *
     * @param target Target
     * @return True when absolute
     */
    private static boolean absolute(final String target) {
        return target.startsWith("/")
            || target.length() > 1 && target.charAt(1) == ':'
            && Character.isLetter(target.charAt(0));
    }

    /**
     * A refusal naming a link and a path.
     *
     * @param format Message, with two {@code %s}
     * @param name A link
     * @param other Its target or another link
     * @return Refusal
     */
    private static StripTopDirectory.Refused refused(
        final String format, final String name, final String other
    ) {
        return new StripTopDirectory.Refused(
            String.format(format, ArchiveLinks.shown(name), ArchiveLinks.shown(other))
        );
    }

    /**
     * A name as a message shows it: at most 200 characters.
     *
     * @param name Name
     * @return Text
     */
    private static String shown(final String name) {
        final String res;
        if (name.length() > 200) {
            res = name.substring(0, 200) + "...";
        } else {
            res = name;
        }
        return res;
    }

    /**
     * A path seen in the archive.
     *
     * @since 2.2.21
     */
    private static final class Node {

        /**
         * Children by folded segment; made with the first child.
         */
        private Map<String, Node> children;

        /**
         * The symbolic link at this path, if any.
         */
        private String link;

        /**
         * The first link whose walk passed this path and then climbed with
         * {@code ..}, if any.
         */
        private String climbed;

        /**
         * The first hard link that points through or at this path, if any.
         */
        private String hard;

        /**
         * The first entry under this path, if any.
         */
        private String below;

        /**
         * A child.
         *
         * @param key Folded segment
         * @return Child, or null
         */
        Node child(final String key) {
            final Node res;
            if (this.children == null) {
                res = null;
            } else {
                res = this.children.get(key);
            }
            return res;
        }

        /**
         * Add a child.
         *
         * @param key Folded segment
         * @param node Child
         */
        void put(final String key, final Node node) {
            if (this.children == null) {
                this.children = new HashMap<>(4);
            }
            this.children.put(key, node);
        }
    }
}
