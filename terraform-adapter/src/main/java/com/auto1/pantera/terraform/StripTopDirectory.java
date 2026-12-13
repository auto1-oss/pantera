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

import io.reactivex.Emitter;
import io.reactivex.Flowable;
import io.reactivex.schedulers.Schedulers;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * A GitHub archive of a module re-packed while it streams: every entry
 * loses the first component of its path, the {@code <repo>-<commit>/}
 * directory GitHub puts everything in, so the module is at the root of the
 * archive a client unpacks.
 *
 * <p>The archive is refused ({@link Refused}) when it does not have exactly
 * one top directory; when the name of an entry is absolute or has a
 * {@code ..} segment once that directory is stripped, or has a backslash;
 * when a link leaves the archive: a symbolic link whose target, resolved
 * from the link's directory, leaves the root, or that gets there through
 * another symbolic link (a {@code ..} after a link); a hard link to a path
 * outside the top directory, or through or to a symbolic link; when an
 * entry is a device, a FIFO, a sparse file or of any other type than a file,
 * a directory or a link; when it holds more than {@value #MAX_ENTRIES}
 * entries or more than 512 MiB uncompressed. Those are counted while the
 * archive streams; nothing holds more of it than a chunk, apart from the
 * names of its links (at most {@value #MAX_LINK_TEXT} characters).</p>
 *
 * <p>The last bytes of the re-packed archive, the end of the tar and the
 * gzip trailer, are produced only once the whole archive was read and
 * checked: a refusal or a failure of the upstream on the way fails the body
 * before them, so neither a client nor a cache writer ever has a whole
 * archive that was refused. The first {@value #PRIME} bytes are made before
 * the body is handed out ({@link #start()}), so a module archive of that
 * size is checked whole before any byte goes to a client.</p>
 *
 * <p>The upstream body is read through a blocking stream on the
 * {@link Schedulers#io()} pool, one chunk ahead, pulled by the reader of
 * the re-packed body. It is read once.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class StripTopDirectory {

    /**
     * Most bytes of the uncompressed archive.
     */
    static final long MAX_BYTES = 512L * 1024L * 1024L;

    /**
     * Most entries.
     */
    static final int MAX_ENTRIES = 100_000;

    /**
     * Size of the chunks of the re-packed body.
     */
    private static final int CHUNK = 16 * 1024;

    /**
     * Bytes made before the body is handed out.
     */
    private static final int PRIME = 1024 * 1024;

    /**
     * Most characters of link names and targets kept for the check at the
     * end of the archive.
     */
    private static final int MAX_LINK_TEXT = 4 * 1024 * 1024;

    /**
     * How long the upstream may send nothing.
     */
    private static final long STALL_MINUTES = 5L;

    /**
     * Where the blocking reads run.
     */
    private static final Executor IO = command -> Schedulers.io().scheduleDirect(command);

    /**
     * The archive as the upstream sends it.
     */
    private final Publisher<ByteBuffer> origin;

    /**
     * Most bytes of the uncompressed archive.
     */
    private final long max;

    /**
     * Most entries.
     */
    private final int entries;

    /**
     * Bytes of the re-packed archive produced.
     */
    private final AtomicLong produced;

    /**
     * SHA-256 of the re-packed archive, once it is whole.
     */
    private final AtomicReference<String> sum;

    /**
     * Ctor.
     *
     * @param origin The archive as the upstream sends it
     */
    StripTopDirectory(final Publisher<ByteBuffer> origin) {
        this(origin, StripTopDirectory.MAX_BYTES, StripTopDirectory.MAX_ENTRIES);
    }

    /**
     * Ctor with limits.
     *
     * @param origin The archive as the upstream sends it
     * @param max Most bytes of the uncompressed archive
     * @param entries Most entries
     */
    StripTopDirectory(final Publisher<ByteBuffer> origin, final long max, final int entries) {
        this.origin = origin;
        this.max = max;
        this.entries = entries;
        this.produced = new AtomicLong();
        this.sum = new AtomicReference<>("");
    }

    /**
     * Start: re-pack the first {@value #PRIME} bytes.
     *
     * @return The re-packed body, to be read once; fails with
     *  {@link Refused} when the archive is refused before then, or with
     *  the upstream's failure
     */
    CompletableFuture<Flowable<ByteBuffer>> start() {
        final Repack repack = new Repack();
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    repack.prime();
                } catch (final IOException | RuntimeException err) {
                    repack.close();
                    throw new CompletionException(err);
                }
                return Flowable.using(
                    () -> repack,
                    state -> Flowable.<ByteBuffer>generate(state::emit),
                    Repack::close
                ).subscribeOn(Schedulers.io());
            },
            StripTopDirectory.IO
        );
    }

    /**
     * Bytes of the re-packed archive produced so far: its size once the
     * body ended.
     *
     * @return Count
     */
    long size() {
        return this.produced.get();
    }

    /**
     * SHA-256 of the re-packed archive.
     *
     * @return Lower-case hex once the body ended, else empty
     */
    String sha256() {
        return this.sum.get();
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
     * Whether a path has a {@code ..} segment.
     *
     * @param path Path
     * @return True when it has
     */
    private static boolean dotdot(final String path) {
        boolean res = false;
        for (final String seg : path.split("/", -1)) {
            if ("..".equals(seg)) {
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
    private static List<String> segments(final String path) {
        final List<String> res = new ArrayList<>(0);
        for (final String seg : path.split("/", -1)) {
            if (!seg.isEmpty() && !".".equals(seg)) {
                res.add(seg);
            }
        }
        return res;
    }

    /**
     * The re-pack of one archive: the streams and what is known of the
     * archive so far. Used by one thread at a time, the reader of the body.
     *
     * @since 2.2.21
     */
    @SuppressWarnings("PMD.TooManyMethods")
    private final class Repack {

        /**
         * The upstream body as a stream.
         */
        private final Source source;

        /**
         * Re-packed bytes not handed out yet.
         */
        private final ByteArrayOutputStream sink;

        /**
         * Buffer of the copy of a file.
         */
        private final byte[] buffer;

        /**
         * Digest of the bytes handed out.
         */
        private final MessageDigest digest; // NOPMD AvoidMessageDigestField - one re-pack, used by one thread at a time

        /**
         * Symbolic links: path without the top directory, and target.
         */
        private final List<String[]> symlinks;

        /**
         * Hard links: path and target, both without the top directory.
         */
        private final List<String[]> hardlinks;

        /**
         * Whether the re-pack was closed: the body is over or its reader
         * went away.
         */
        private final AtomicBoolean closed;

        /**
         * The uncompressed archive, counted.
         */
        private Counted plain;

        /**
         * The archive being read.
         */
        private TarArchiveInputStream input;

        /**
         * The gzip stream of the re-packed archive.
         */
        private GZIPOutputStream gzip;

        /**
         * The re-packed archive.
         */
        private TarArchiveOutputStream output;

        /**
         * The top directory, once the first entry named it.
         */
        private String top;

        /**
         * Entries read.
         */
        private int count;

        /**
         * Characters of link names and targets kept.
         */
        private long links;

        /**
         * Whether the data of a file is being copied.
         */
        private boolean copying;

        /**
         * Whether the archive was read whole and the re-packed one ended.
         */
        private boolean finished;

        /**
         * Ctor.
         */
        Repack() {
            this.source = new Source();
            this.sink = new ByteArrayOutputStream(StripTopDirectory.CHUNK * 2);
            this.buffer = new byte[StripTopDirectory.CHUNK];
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (final NoSuchAlgorithmException err) {
                throw new IllegalStateException(err);
            }
            this.symlinks = new ArrayList<>(0);
            this.hardlinks = new ArrayList<>(0);
            this.closed = new AtomicBoolean();
        }

        /**
         * Open the streams and re-pack the first bytes.
         *
         * @throws IOException When the archive is refused or cannot be read
         */
        void prime() throws IOException {
            this.source.open(StripTopDirectory.this.origin);
            this.fill(
                StripTopDirectory.PRIME,
                () -> {
                    final BufferedInputStream raw = new BufferedInputStream(
                        this.source, StripTopDirectory.CHUNK
                    );
                    raw.mark(2);
                    final int first = raw.read();
                    final int second = raw.read();
                    raw.reset();
                    final InputStream unpacked;
                    if (first == 0x1f && second == 0x8b) {
                        unpacked = new GZIPInputStream(raw, StripTopDirectory.CHUNK);
                    } else {
                        // An HTTP client that decoded a gzip content-coding
                        // hands on the tar itself.
                        unpacked = raw;
                    }
                    this.plain = new Counted(unpacked, StripTopDirectory.this.max);
                    this.input = new TarArchiveInputStream(
                        this.plain, StandardCharsets.UTF_8.name()
                    );
                    this.gzip = new GZIPOutputStream(this.sink, StripTopDirectory.CHUNK);
                    this.output = new TarArchiveOutputStream(
                        this.gzip, StandardCharsets.UTF_8.name()
                    );
                    this.output.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                    this.output.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                }
            );
        }

        /**
         * Hand out the next chunk, or end the body.
         *
         * @param emitter Emitter of the body
         */
        void emit(final Emitter<ByteBuffer> emitter) {
            try {
                if (this.sink.size() == 0 && !this.finished) {
                    this.fill(StripTopDirectory.CHUNK, () -> { });
                }
                if (this.sink.size() > 0) {
                    final byte[] bytes = this.sink.toByteArray();
                    this.sink.reset();
                    this.digest.update(bytes);
                    StripTopDirectory.this.produced.addAndGet(bytes.length);
                    emitter.onNext(ByteBuffer.wrap(bytes));
                } else {
                    StripTopDirectory.this.sum.set(
                        HexFormat.of().formatHex(this.digest.digest())
                    );
                    emitter.onComplete();
                }
            } catch (final IOException err) {
                // A reader that went away hears nothing more.
                if (!this.closed.get()) {
                    emitter.onError(err);
                }
            }
        }

        /**
         * Close everything; the upstream body is cancelled unless it ended.
         */
        void close() {
            if (this.closed.compareAndSet(false, true)) {
                this.source.close();
                Repack.quietly(this.input);
                Repack.quietly(this.output);
                Repack.quietly(this.gzip);
            }
        }

        /**
         * Re-pack until a number of bytes waits to be handed out or the
         * archive ended. A failure of the archive itself is a refusal; a
         * failure of the upstream is passed on as it is.
         *
         * @param target Bytes wanted
         * @param before What to do first
         * @throws IOException When refused or when the upstream failed
         */
        @SuppressWarnings("PMD.AvoidCatchingGenericException")
        private void fill(final int target, final Work before) throws IOException {
            try {
                before.run();
                while (this.sink.size() < target && !this.finished) {
                    this.step();
                }
            } catch (final IOException | RuntimeException err) {
                throw this.failure(err);
            }
        }

        /**
         * What a failure of the re-pack is: a refusal stays one; a failure
         * of the upstream is passed on as it is, whatever stream raised it;
         * any other failure to read the archive is a refusal.
         *
         * @param err Failure
         * @return The failure to throw
         */
        private IOException failure(final Exception err) {
            final IOException upstream = this.source.failure();
            final IOException res;
            if (err instanceof Refused refused) {
                res = refused;
            } else if (upstream != null) {
                res = upstream;
            } else if (this.closed.get()) {
                res = new IOException("The re-pack was closed", err);
            } else {
                res = new Refused("the archive cannot be read: " + err.getMessage(), err);
            }
            return res;
        }

        /**
         * One step: a piece of a file's data, or the next entry, or the end.
         *
         * @throws IOException When refused or when the archive cannot be read
         */
        private void step() throws IOException {
            if (this.copying) {
                final int read = this.input.read(this.buffer);
                if (read < 0) {
                    this.output.closeArchiveEntry();
                    this.copying = false;
                } else {
                    this.output.write(this.buffer, 0, read);
                }
            } else {
                final TarArchiveEntry entry = this.input.getNextEntry();
                if (entry == null) {
                    this.end();
                } else {
                    this.entry(entry);
                }
            }
        }

        /**
         * Re-pack an entry.
         *
         * @param entry Entry as read
         * @throws IOException When refused
         */
        private void entry(final TarArchiveEntry entry) throws IOException {
            this.count += 1;
            if (this.count > StripTopDirectory.this.entries) {
                throw new Refused(
                    String.format(
                        "it has more than %d entries", StripTopDirectory.this.entries
                    )
                );
            }
            if (!entry.isGlobalPaxHeader()) {
                final Kind kind = Repack.kind(entry);
                final String rest = this.stripped(entry.getName(), kind == Kind.DIR);
                if (!rest.isEmpty()) {
                    this.write(entry, kind, rest);
                }
            }
        }

        /**
         * Write an entry under its stripped name.
         *
         * @param entry Entry as read
         * @param kind Kind
         * @param name Name without the top directory
         * @throws IOException When refused
         */
        private void write(final TarArchiveEntry entry, final Kind kind, final String name)
            throws IOException {
            final TarArchiveEntry out;
            switch (kind) {
                case DIR:
                    out = new TarArchiveEntry(
                        name.endsWith("/") ? name : name + "/", TarConstants.LF_DIR, true
                    );
                    break;
                case SYMLINK:
                    out = new TarArchiveEntry(name, TarConstants.LF_SYMLINK, true);
                    out.setLinkName(this.symlink(name, entry.getLinkName()));
                    break;
                case HARDLINK:
                    out = new TarArchiveEntry(name, TarConstants.LF_LINK, true);
                    out.setLinkName(this.hardlink(name, entry.getLinkName()));
                    break;
                default:
                    out = new TarArchiveEntry(name, TarConstants.LF_NORMAL, true);
                    out.setSize(entry.getSize());
                    break;
            }
            out.setMode(entry.getMode() & 0777); // NOPMD AvoidUsingOctalValues - permission bits; set-id and sticky bits are dropped
            out.setModTime(entry.getModTime());
            this.output.putArchiveEntry(out);
            if (kind == Kind.FILE && entry.getSize() > 0L) {
                this.copying = true;
            } else {
                this.output.closeArchiveEntry();
            }
        }

        /**
         * The name of an entry without the top directory, checked.
         *
         * @param name Name as read
         * @param dir Whether the entry is a directory
         * @return Name without the top directory; empty for the top
         *  directory itself
         * @throws Refused When the name is not usable
         */
        private String stripped(final String name, final boolean dir) throws Refused {
            if (name.indexOf('\\') >= 0) {
                throw new Refused("an entry name has a backslash: " + Repack.shown(name));
            }
            final int slash = name.indexOf('/');
            final String first;
            final String rest;
            if (slash < 0) {
                first = name;
                rest = "";
            } else {
                first = name.substring(0, slash);
                rest = name.substring(slash + 1);
            }
            if (first.isEmpty()) {
                throw new Refused("an entry name is absolute: " + Repack.shown(name));
            }
            if (this.top == null) {
                if (".".equals(first) || "..".equals(first) || rest.isEmpty() && !dir) {
                    throw new Refused(
                        "it has no top directory: its first entry is " + Repack.shown(name)
                    );
                }
                this.top = first;
            } else if (!this.top.equals(first)) {
                throw new Refused(
                    String.format(
                        "it has more than one top directory: %s and %s",
                        Repack.shown(this.top), Repack.shown(first)
                    )
                );
            }
            if (rest.startsWith("/")) {
                throw new Refused("an entry name is absolute: " + Repack.shown(name));
            }
            if (StripTopDirectory.dotdot(rest)) {
                throw new Refused("an entry name has a '..' segment: " + Repack.shown(name));
            }
            final String res;
            if (StripTopDirectory.segments(rest).isEmpty()) {
                if (!dir) {
                    throw new Refused(
                        "an entry other than a directory has the name of the top directory: "
                            + Repack.shown(name)
                    );
                }
                res = "";
            } else {
                res = rest;
            }
            return res;
        }

        /**
         * Check a symbolic link: its target, from the link's directory, must
         * stay in the archive. It is checked again with every other link at
         * the end of the archive.
         *
         * @param name Name of the link, without the top directory
         * @param target Target
         * @return Target
         * @throws Refused When it leaves the archive
         */
        private String symlink(final String name, final String target) throws Refused {
            if (target.isEmpty() || target.indexOf('\\') >= 0
                || StripTopDirectory.absolute(target)) {
                throw new Refused(
                    String.format(
                        "the link %s points at %s", Repack.shown(name), Repack.shown(target)
                    )
                );
            }
            final List<String> path = StripTopDirectory.segments(name);
            int depth = path.size() - 1;
            for (final String seg : StripTopDirectory.segments(target)) {
                if ("..".equals(seg)) {
                    depth -= 1;
                    if (depth < 0) {
                        throw new Refused(
                            String.format(
                                "the link %s points outside the archive: %s",
                                Repack.shown(name), Repack.shown(target)
                            )
                        );
                    }
                } else {
                    depth += 1;
                }
            }
            this.kept(name, target);
            this.symlinks.add(new String[] {name, target});
            return target;
        }

        /**
         * Check a hard link: its target is a path in the archive, under the
         * top directory. It is checked against the symbolic links at the end
         * of the archive.
         *
         * @param name Name of the link, without the top directory
         * @param target Target as read
         * @return Target without the top directory
         * @throws Refused When it leaves the top directory
         */
        private String hardlink(final String name, final String target) throws Refused {
            final String prefix = this.top + "/";
            if (!target.startsWith(prefix) || target.indexOf('\\') >= 0) {
                throw new Refused(
                    String.format(
                        "the hard link %s points at %s", Repack.shown(name), Repack.shown(target)
                    )
                );
            }
            final String rest = target.substring(prefix.length());
            if (StripTopDirectory.segments(rest).isEmpty() || rest.startsWith("/")
                || StripTopDirectory.dotdot(rest)) {
                throw new Refused(
                    String.format(
                        "the hard link %s points at %s", Repack.shown(name), Repack.shown(target)
                    )
                );
            }
            this.kept(name, rest);
            this.hardlinks.add(new String[] {name, rest});
            return rest;
        }

        /**
         * Count the text of a link kept for the end.
         *
         * @param name Name
         * @param target Target
         * @throws Refused When too much is kept
         */
        private void kept(final String name, final String target) throws Refused {
            this.links += name.length() + target.length();
            if (this.links > StripTopDirectory.MAX_LINK_TEXT) {
                throw new Refused("its links are too many or too long");
            }
        }

        /**
         * The end of the archive: read the rest of the stream (the gzip
         * trailer is checked), check the links together, and only then end
         * the re-packed archive.
         *
         * @throws IOException When refused or when the archive cannot be read
         */
        private void end() throws IOException {
            // The rest of the stream is read for its checks only.
            int read;
            do {
                read = this.plain.read(this.buffer);
            } while (read >= 0);
            if (this.top == null) {
                throw new Refused("it has no entry");
            }
            this.linked();
            this.output.finish();
            this.gzip.finish();
            this.finished = true;
            this.source.close();
        }

        /**
         * Check the links together: a symbolic link must not leave the root
         * through another one (a {@code ..} after a link resolves from where
         * that link points, not from where it is), and a hard link must not
         * point through or at a symbolic link.
         *
         * @throws Refused When a link leaves the archive that way
         */
        private void linked() throws Refused {
            final Node root = new Node();
            for (final String[] link : this.symlinks) {
                root.add(StripTopDirectory.segments(link[0]));
            }
            for (final String[] link : this.symlinks) {
                final List<String> walk = StripTopDirectory.segments(link[0]);
                walk.remove(walk.size() - 1);
                walk.addAll(StripTopDirectory.segments(link[1]));
                if (root.leaves(walk)) {
                    throw new Refused(
                        String.format(
                            "the link %s points outside the archive through another link: %s",
                            Repack.shown(link[0]), Repack.shown(link[1])
                        )
                    );
                }
            }
            for (final String[] link : this.hardlinks) {
                if (root.touches(StripTopDirectory.segments(link[1]))) {
                    throw new Refused(
                        String.format(
                            "the hard link %s points through or at a symbolic link: %s",
                            Repack.shown(link[0]), Repack.shown(link[1])
                        )
                    );
                }
            }
        }

        /**
         * The kind of an entry.
         *
         * @param entry Entry
         * @return Kind
         * @throws Refused For any kind but a file, a directory or a link
         */
        private static Kind kind(final TarArchiveEntry entry) throws Refused {
            final byte flag = entry.getLinkFlag();
            final Kind res;
            if (entry.isSparse()) {
                throw new Refused("an entry is a sparse file: " + Repack.shown(entry.getName()));
            } else if (flag == TarConstants.LF_DIR) {
                res = Kind.DIR;
            } else if (flag == TarConstants.LF_NORMAL || flag == TarConstants.LF_OLDNORM) {
                if (entry.getName().endsWith("/")) {
                    res = Kind.DIR;
                } else {
                    res = Kind.FILE;
                }
            } else if (flag == TarConstants.LF_SYMLINK) {
                res = Kind.SYMLINK;
            } else if (flag == TarConstants.LF_LINK) {
                res = Kind.HARDLINK;
            } else if (flag == TarConstants.LF_CHR || flag == TarConstants.LF_BLK) {
                throw new Refused("an entry is a device: " + Repack.shown(entry.getName()));
            } else if (flag == TarConstants.LF_FIFO) {
                throw new Refused("an entry is a FIFO: " + Repack.shown(entry.getName()));
            } else {
                throw new Refused(
                    String.format(
                        "an entry is of type '%c': %s", (char) flag, Repack.shown(entry.getName())
                    )
                );
            }
            return res;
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
         * Close a stream, ignoring its failure: the re-pack is over. A reader
         * that went away closes it while the reader's thread may still be
         * using it, so any failure is possible and none matters.
         *
         * @param stream Stream, if opened
         */
        @SuppressWarnings("PMD.AvoidCatchingGenericException")
        private static void quietly(final java.io.Closeable stream) {
            if (stream != null) {
                try {
                    stream.close();
                } catch (final IOException | RuntimeException ignored) {
                    // Over either way.
                }
            }
        }
    }

    /**
     * Kind of an entry that is kept.
     *
     * @since 2.2.21
     */
    private enum Kind {
        /**
         * A file.
         */
        FILE,

        /**
         * A directory.
         */
        DIR,

        /**
         * A symbolic link.
         */
        SYMLINK,

        /**
         * A hard link.
         */
        HARDLINK
    }

    /**
     * Work that may fail with an I/O error.
     *
     * @since 2.2.21
     */
    @FunctionalInterface
    private interface Work {

        /**
         * Do it.
         *
         * @throws IOException When it fails
         */
        void run() throws IOException;
    }

    /**
     * The symbolic links of an archive as a tree of path segments.
     *
     * @since 2.2.21
     */
    private static final class Node {

        /**
         * Children by segment.
         */
        private final Map<String, Node> children = new HashMap<>();

        /**
         * Whether the path to this node is a symbolic link.
         */
        private boolean link;

        /**
         * Add a link.
         *
         * @param path Its path
         */
        void add(final List<String> path) {
            Node node = this;
            for (final String seg : path) {
                node = node.children.computeIfAbsent(seg, none -> new Node());
            }
            node.link = true;
        }

        /**
         * Whether a walk from the root leaves it: it goes above the root, or
         * has a {@code ..} after a symbolic link.
         *
         * @param walk Segments, none empty or {@code .}
         * @return True when it leaves
         */
        boolean leaves(final List<String> walk) {
            final List<Node> path = new ArrayList<>(walk.size());
            Node node = this;
            boolean linked = false;
            boolean res = false;
            for (final String seg : walk) {
                if ("..".equals(seg)) {
                    if (linked || path.isEmpty()) {
                        res = true;
                        break;
                    }
                    node = path.remove(path.size() - 1);
                } else {
                    path.add(node);
                    node = Node.child(node, seg);
                    linked = linked || node != null && node.link;
                }
            }
            return res;
        }

        /**
         * Whether a path goes through or to a symbolic link.
         *
         * @param walk Segments, none empty, {@code .} or {@code ..}
         * @return True when it does
         */
        boolean touches(final List<String> walk) {
            Node node = this;
            boolean res = false;
            for (final String seg : walk) {
                node = Node.child(node, seg);
                if (node == null) {
                    break;
                }
                if (node.link) {
                    res = true;
                    break;
                }
            }
            return res;
        }

        /**
         * A child, if the tree has it.
         *
         * @param node Node, or null off the tree
         * @param seg Segment
         * @return Child, or null
         */
        private static Node child(final Node node, final String seg) {
            final Node res;
            if (node == null) {
                res = null;
            } else {
                res = node.children.get(seg);
            }
            return res;
        }
    }

    /**
     * The uncompressed archive, counted against the limit.
     *
     * @since 2.2.21
     */
    private static final class Counted extends FilterInputStream {

        /**
         * Most bytes.
         */
        private final long max;

        /**
         * Bytes read.
         */
        private long total;

        /**
         * Ctor.
         *
         * @param origin Stream
         * @param max Most bytes
         */
        Counted(final InputStream origin, final long max) {
            super(origin);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            final int res = super.read();
            if (res >= 0) {
                this.add(1);
            }
            return res;
        }

        @Override
        public int read(final byte[] buf, final int off, final int len) throws IOException {
            final int res = super.read(buf, off, len);
            if (res > 0) {
                this.add(res);
            }
            return res;
        }

        @Override
        public long skip(final long len) throws IOException {
            final long res = super.skip(len);
            if (res > 0L) {
                this.add(res);
            }
            return res;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        /**
         * Count bytes read.
         *
         * @param read Bytes
         * @throws Refused Beyond the limit
         */
        private void add(final long read) throws Refused {
            this.total += read;
            if (this.total > this.max) {
                throw new Refused(
                    String.format(
                        "it is larger than %d MiB uncompressed", this.max / (1024L * 1024L)
                    )
                );
            }
        }
    }

    /**
     * The upstream body as a blocking stream: one chunk is asked for ahead
     * of the one being read. A failure of the upstream is thrown as it is
     * and remembered; so is a stall of more than {@value #STALL_MINUTES}
     * minutes.
     *
     * @since 2.2.21
     */
    private static final class Source extends InputStream implements Subscriber<ByteBuffer> {

        /**
         * The upstream ended.
         */
        private static final Object END = new Object();

        /**
         * The stream was closed.
         */
        private static final Object CLOSED = new Object();

        /**
         * Chunks and signals of the upstream.
         */
        private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();

        /**
         * Subscription to the upstream.
         */
        private final AtomicReference<Subscription> subscription = new AtomicReference<>();

        /**
         * Whether the stream was closed.
         */
        private final AtomicBoolean closed = new AtomicBoolean();

        /**
         * The upstream's failure, if it failed.
         */
        private final AtomicReference<IOException> failed = new AtomicReference<>();

        /**
         * Chunk being read.
         */
        private ByteBuffer current;

        /**
         * Whether the upstream ended.
         */
        private boolean ended;

        /**
         * Subscribe to the upstream.
         *
         * @param origin Upstream body
         */
        void open(final Publisher<ByteBuffer> origin) {
            origin.subscribe(this);
        }

        /**
         * The upstream's failure.
         *
         * @return Failure, or null when it did not fail
         */
        IOException failure() {
            return this.failed.get();
        }

        @Override
        public void onSubscribe(final Subscription sub) {
            if (!this.subscription.compareAndSet(null, sub) || this.closed.get()) {
                sub.cancel();
            } else {
                sub.request(1L);
            }
        }

        @Override
        public void onNext(final ByteBuffer buf) {
            this.queue.offer(buf);
        }

        @Override
        public void onError(final Throwable err) {
            this.queue.offer(err);
        }

        @Override
        public void onComplete() {
            this.queue.offer(Source.END);
        }

        @Override
        public int read() throws IOException {
            final byte[] one = new byte[1];
            final int res;
            if (this.read(one, 0, 1) < 0) {
                res = -1;
            } else {
                res = one[0] & 0xFF;
            }
            return res;
        }

        @Override
        public int read(final byte[] buf, final int off, final int len) throws IOException {
            int res = 0;
            if (len > 0) {
                while (!this.ended && (this.current == null || !this.current.hasRemaining())) {
                    this.next();
                }
                if (this.ended) {
                    res = -1;
                } else {
                    res = Math.min(len, this.current.remaining());
                    this.current.get(buf, off, res);
                }
            }
            return res;
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                final Subscription sub = this.subscription.get();
                if (sub != null) {
                    sub.cancel();
                }
                this.queue.clear();
                this.queue.offer(Source.CLOSED);
            }
        }

        /**
         * Take the next signal of the upstream.
         *
         * @throws IOException When the upstream failed or stalled, or the
         *  stream was closed
         */
        private void next() throws IOException {
            if (this.closed.get()) {
                throw new IOException("The upstream body was closed");
            }
            final Object item;
            try {
                item = this.queue.poll(StripTopDirectory.STALL_MINUTES, TimeUnit.MINUTES);
            } catch (final InterruptedException err) {
                Thread.currentThread().interrupt();
                final InterruptedIOException io = new InterruptedIOException(
                    "Interrupted while the upstream body was read"
                );
                io.initCause(err);
                throw io;
            }
            if (item == null) {
                final IOException err = new IOException(
                    String.format(
                        "The upstream sent nothing for %d minutes", StripTopDirectory.STALL_MINUTES
                    )
                );
                this.failed.compareAndSet(null, err);
                this.close();
                throw err;
            } else if (item == Source.END) {
                this.ended = true;
            } else if (item == Source.CLOSED) {
                throw new IOException("The upstream body was closed");
            } else if (item instanceof Throwable err) {
                final IOException failure;
                if (err instanceof IOException io) {
                    failure = io;
                } else {
                    failure = new IOException("The upstream body failed", err);
                }
                this.failed.compareAndSet(null, failure);
                throw failure;
            } else {
                this.current = (ByteBuffer) item;
                this.subscription.get().request(1L);
            }
        }
    }

    /**
     * An archive this repository does not serve.
     *
     * @since 2.2.21
     */
    static final class Refused extends IOException {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         *
         * @param why Why, completing "The archive is refused: "
         */
        Refused(final String why) {
            super("The archive is refused: " + why);
        }

        /**
         * Ctor.
         *
         * @param why Why
         * @param cause Cause
         */
        Refused(final String why, final Throwable cause) {
            super("The archive is refused: " + why, cause);
        }
    }
}
