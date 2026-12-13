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

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.archivers.tar.TarUtils;

/**
 * The uncompressed tar stream as the tar reader gets it, where only the
 * headers {@code git archive} writes pass: the archives of codeload are
 * always its output. Every header is read on the raw blocks, as they go by,
 * before the reader parses it; a header that does not pass refuses the
 * archive ({@link StripTopDirectory.Refused}), so the reader never sees it.
 *
 * <ul>
 *   <li>A header is a POSIX ustar header ({@code ustar\0}, version
 *   {@code 00}) with a valid checksum.</li>
 *   <li>Its type is a regular file ({@code 0} or NUL), a directory
 *   ({@code 5}, no data), a symbolic link ({@code 2}, no data), a PAX header
 *   ({@code x}: at most one per entry, at most {@value #MAX_PAX} bytes, the
 *   keys {@code path}, {@code linkpath} and {@code mtime} only, directly
 *   before its entry) or the global PAX header ({@code g}: only as the very
 *   first header, at most {@value #MAX_PAX} bytes, the key {@code comment}
 *   only). Any other type is refused: GNU long names, hard links, devices,
 *   FIFOs, sparse files, any vendor type.</li>
 *   <li>Only a directory has a name that ends with {@code /} (its name as
 *   the reader takes it: prefix, name, or the PAX {@code path}); the reader
 *   reads no data for such an entry, whatever its header says.</li>
 *   <li>PAX records are well formed: each {@code <length> <key>=<value>\n},
 *   the length in bytes, the records covering the data exactly.</li>
 * </ul>
 *
 * <p>So the guard follows the framing itself, from the first byte to the
 * end of the archive (the first empty block): a header, then its data. While
 * the reader looks for the next entry ({@link #arm()} to {@link #disarm()})
 * every byte it pulls is counted as well, and more than {@value #MOST}
 * bytes refuse the archive: no entry of a {@code git archive} has more
 * header bytes.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class TarHeaderGuard extends FilterInputStream {

    /**
     * Most bytes the reader may pull while it looks for the next entry.
     */
    static final int MOST = 16 * 1024;

    /**
     * Most bytes of a PAX header.
     */
    static final int MAX_PAX = 4096;

    /**
     * Keys of a PAX header of an entry.
     */
    private static final Set<String> ENTRY_KEYS = Set.of("path", "linkpath", "mtime");

    /**
     * Keys of the global PAX header.
     */
    private static final Set<String> GLOBAL_KEYS = Set.of("comment");

    /**
     * Size of a tar block.
     */
    private static final int BLOCK = 512;

    /**
     * The header being read.
     */
    private final byte[] header = new byte[TarHeaderGuard.BLOCK];

    /**
     * Bytes the reader pulled so far.
     */
    private long total;

    /**
     * Whether the reader looks for the next entry.
     */
    private boolean armed;

    /**
     * Bytes it pulled since.
     */
    private long pulled;

    /**
     * Whether headers are still read: until the end of the archive.
     */
    private boolean headers = true;

    /**
     * Offset of the next header.
     */
    private long next;

    /**
     * Bytes of the current header read so far.
     */
    private int filled;

    /**
     * Type of the PAX header whose data is being kept.
     */
    private byte kind;

    /**
     * Offset where its data ends.
     */
    private long end;

    /**
     * Its data, kept to be checked once whole.
     */
    private ByteArrayOutputStream data;

    /**
     * Whether a PAX header waits for its entry.
     */
    private boolean pending;

    /**
     * The {@code path} that PAX header gives its entry, if any.
     */
    private String path;

    /**
     * Ctor.
     *
     * @param origin The uncompressed tar stream
     */
    TarHeaderGuard(final InputStream origin) {
        super(origin);
    }

    /**
     * The reader is about to look for the next entry.
     */
    void arm() {
        this.armed = true;
        this.pulled = 0L;
    }

    /**
     * The reader found the next entry, or the end.
     */
    void disarm() {
        this.armed = false;
    }

    @Override
    public int read() throws IOException {
        final byte[] one = new byte[1];
        int res;
        do {
            res = this.read(one, 0, 1);
        } while (res == 0);
        if (res > 0) {
            res = one[0] & 0xFF;
        }
        return res;
    }

    @Override
    public int read(final byte[] buf, final int off, final int len) throws IOException {
        final int res = super.read(buf, off, len);
        if (res > 0) {
            if (this.armed) {
                this.pulled += res;
                if (this.pulled > TarHeaderGuard.MOST) {
                    throw new StripTopDirectory.Refused(
                        String.format(
                            "the tar headers of one entry hold more than %d bytes",
                            TarHeaderGuard.MOST
                        )
                    );
                }
            }
            if (this.headers) {
                this.seen(buf, off, res);
            }
            this.total += res;
        }
        return res;
    }

    @Override
    public long skip(final long len) throws IOException {
        final byte[] scratch = new byte[TarHeaderGuard.BLOCK * 16];
        long done = 0L;
        while (done < len) {
            final int read = this.read(scratch, 0, (int) Math.min(scratch.length, len - done));
            if (read < 0) {
                break;
            }
            done += read;
        }
        return done;
    }

    @Override
    public int available() {
        return 0;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public void mark(final int limit) {
        // Not supported: what was read is not read again.
    }

    @Override
    public void reset() throws IOException {
        throw new IOException("mark/reset is not supported");
    }

    /**
     * Bytes that went by: data is passed over, headers and PAX data are
     * checked.
     *
     * @param buf Buffer
     * @param off Offset of the bytes
     * @param len Number of bytes
     * @throws IOException When a header is refused
     */
    private void seen(final byte[] buf, final int off, final int len) throws IOException {
        int pos = 0;
        while (pos < len && this.headers) {
            final long at = this.total + pos;
            if (this.data != null && at < this.end) {
                final int take = (int) Math.min(len - pos, this.end - at);
                this.data.write(buf, off + pos, take);
                pos += take;
                if (at + take == this.end) {
                    this.whole();
                }
            } else if (at < this.next) {
                pos += (int) Math.min(len - pos, this.next - at);
            } else {
                final int take = Math.min(len - pos, TarHeaderGuard.BLOCK - this.filled);
                System.arraycopy(buf, off + pos, this.header, this.filled, take);
                this.filled += take;
                pos += take;
                if (this.filled == TarHeaderGuard.BLOCK) {
                    this.filled = 0;
                    this.parsed(this.next, this.next + TarHeaderGuard.BLOCK);
                }
            }
        }
    }

    /**
     * A whole header was read.
     *
     * @param start Offset of the header
     * @param after Offset after it
     * @throws IOException When it is refused
     */
    private void parsed(final long start, final long after) throws IOException {
        if (TarHeaderGuard.empty(this.header)) {
            if (this.pending) {
                throw new StripTopDirectory.Refused("a PAX header without its entry");
            }
            // The end of the archive: the reader reads no further entry.
            this.headers = false;
        } else {
            if (!TarUtils.verifyCheckSum(this.header)) {
                throw new StripTopDirectory.Refused(
                    "the archive cannot be read: a tar header has a wrong checksum"
                );
            }
            final byte flag = this.header[TarConstants.LF_OFFSET];
            final boolean entry = flag == TarConstants.LF_NORMAL
                || flag == TarConstants.LF_OLDNORM || flag == TarConstants.LF_DIR
                || flag == TarConstants.LF_SYMLINK;
            final boolean pax = flag == TarConstants.LF_PAX_EXTENDED_HEADER_LC
                || flag == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER;
            if (!entry && !pax) {
                throw new StripTopDirectory.Refused(
                    String.format(
                        "a tar header of type '%c' is not one git archive writes", (char) flag
                    )
                );
            }
            if (!TarHeaderGuard.ustar(this.header)) {
                throw new StripTopDirectory.Refused(
                    "the archive cannot be read: a tar header is not a POSIX ustar header"
                );
            }
            final long size = TarHeaderGuard.size(this.header);
            final String name = TarHeaderGuard.name(this.header);
            if (pax) {
                this.extended(flag, name, size, start, after);
            } else {
                this.entry(flag, name, size, after);
            }
        }
    }

    /**
     * A PAX header: kept until its data is whole.
     *
     * @param flag Type
     * @param name Its name
     * @param size Size of its data
     * @param start Offset of the header
     * @param after Offset after it
     * @throws IOException When it is refused
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private void extended(
        final byte flag, final String name, final long size, final long start, final long after
    ) throws IOException {
        if (size > TarHeaderGuard.MAX_PAX) {
            throw new StripTopDirectory.Refused(
                String.format(
                    "a tar header of type '%c' holds %d bytes, more than %d",
                    (char) flag, size, TarHeaderGuard.MAX_PAX
                )
            );
        }
        if (name.endsWith("/")) {
            throw new StripTopDirectory.Refused(
                String.format("a tar header of type '%c' has a name that ends with /", (char) flag)
            );
        }
        if (flag == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER) {
            if (start != 0L) {
                throw new StripTopDirectory.Refused(
                    "a global PAX header comes only as the first header"
                );
            }
        } else {
            if (this.pending) {
                throw new StripTopDirectory.Refused("two PAX headers for one entry");
            }
            this.pending = true;
        }
        this.kind = flag;
        this.end = after + size;
        this.next = after + TarHeaderGuard.padded(size);
        this.data = new ByteArrayOutputStream((int) size);
        if (size == 0L) {
            this.whole();
        }
    }

    /**
     * The header of an entry: its data follows.
     *
     * @param flag Type
     * @param raw Its name, as the header gives it
     * @param size Size of its data
     * @param after Offset after the header
     * @throws IOException When it is refused
     */
    private void entry(final byte flag, final String raw, final long size, final long after)
        throws IOException {
        final String name;
        if (this.path == null) {
            name = raw;
        } else {
            name = this.path;
        }
        if (flag != TarConstants.LF_DIR && name.endsWith("/")) {
            throw new StripTopDirectory.Refused(
                String.format(
                    "the entry %s of type '%c' has a name that ends with /",
                    TarHeaderGuard.shown(name), (char) flag
                )
            );
        }
        if (flag == TarConstants.LF_DIR && size != 0L) {
            throw new StripTopDirectory.Refused(
                "a directory with data: " + TarHeaderGuard.shown(name)
            );
        }
        if (flag == TarConstants.LF_SYMLINK && size != 0L) {
            throw new StripTopDirectory.Refused(
                "a symbolic link with data: " + TarHeaderGuard.shown(name)
            );
        }
        this.pending = false;
        this.path = null;
        this.next = after + TarHeaderGuard.padded(size);
    }

    /**
     * The data of a PAX header is whole: check its records.
     *
     * @throws IOException When it is refused
     */
    private void whole() throws IOException {
        final byte[] bytes = this.data.toByteArray();
        this.data = null;
        final Set<String> keys;
        if (this.kind == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER) {
            keys = TarHeaderGuard.GLOBAL_KEYS;
        } else {
            keys = TarHeaderGuard.ENTRY_KEYS;
        }
        int pos = 0;
        while (pos < bytes.length) {
            int at = pos;
            long len = 0L;
            while (at < bytes.length && bytes[at] >= '0' && bytes[at] <= '9'
                && len <= bytes.length) {
                len = len * 10 + bytes[at] - '0';
                at += 1;
            }
            if (at == pos || at >= bytes.length || bytes[at] != ' '
                || len > bytes.length - pos || len < at - pos + 4L
                || bytes[pos + (int) len - 1] != '\n') {
                throw new StripTopDirectory.Refused("a PAX record is malformed");
            }
            final int stop = pos + (int) len - 1;
            int equals = -1;
            for (int idx = at + 1; idx < stop && equals < 0; idx += 1) {
                if (bytes[idx] == '=') {
                    equals = idx;
                }
            }
            if (equals <= at + 1) {
                throw new StripTopDirectory.Refused("a PAX record is malformed");
            }
            final String key = new String(bytes, at + 1, equals - at - 1, StandardCharsets.UTF_8);
            if (!keys.contains(key)) {
                throw new StripTopDirectory.Refused(
                    String.format(
                        "a PAX header has the key %s, which git archive does not write",
                        TarHeaderGuard.shown(key)
                    )
                );
            }
            if ("path".equals(key)) {
                this.path = new String(bytes, equals + 1, stop - equals - 1, StandardCharsets.UTF_8);
            }
            pos += (int) len;
        }
    }

    /**
     * Whether a block is empty: the end of the archive.
     *
     * @param block Block
     * @return True when every byte is zero
     */
    private static boolean empty(final byte[] block) {
        boolean res = true;
        for (final byte octet : block) {
            if (octet != 0) {
                res = false;
                break;
            }
        }
        return res;
    }

    /**
     * Whether a header is a POSIX ustar header, as git archive writes.
     *
     * @param header Header
     * @return True for magic {@code ustar\0} and version {@code 00}
     */
    private static boolean ustar(final byte[] header) {
        final byte[] magic = (TarConstants.MAGIC_POSIX + TarConstants.VERSION_POSIX)
            .getBytes(StandardCharsets.US_ASCII);
        boolean res = true;
        for (int idx = 0; idx < magic.length && res; idx += 1) {
            res = header[TarConstants.MAGIC_OFFSET + idx] == magic[idx];
        }
        return res;
    }

    /**
     * The name of a header as the reader takes it from a POSIX header: the
     * prefix, a slash and the name, or the name alone.
     *
     * @param header Header
     * @return Name
     */
    private static String name(final byte[] header) {
        final String name = TarUtils.parseName(header, 0, TarConstants.NAMELEN);
        final String prefix = TarUtils.parseName(header, 345, TarConstants.PREFIXLEN);
        final String res;
        if (prefix.isEmpty()) {
            res = name;
        } else {
            res = prefix + "/" + name;
        }
        return res;
    }

    /**
     * Size field of a header, as the reader reads it.
     *
     * @param header Header
     * @return Size
     * @throws IOException When it is not a size
     */
    private static long size(final byte[] header) throws IOException {
        final long res;
        try {
            res = TarUtils.parseOctalOrBinary(header, 124, 12);
        } catch (final IllegalArgumentException err) {
            throw new StripTopDirectory.Refused(
                "the archive cannot be read: a tar header has no valid size", err
            );
        }
        if (res < 0L) {
            throw new StripTopDirectory.Refused(
                "the archive cannot be read: a tar header has a negative size"
            );
        }
        return res;
    }

    /**
     * A size rounded up to whole blocks.
     *
     * @param size Size
     * @return Padded size
     */
    private static long padded(final long size) {
        return (size + TarHeaderGuard.BLOCK - 1) / TarHeaderGuard.BLOCK * TarHeaderGuard.BLOCK;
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
}
