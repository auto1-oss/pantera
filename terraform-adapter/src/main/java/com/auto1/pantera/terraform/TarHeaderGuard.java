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
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.archivers.tar.TarUtils;

/**
 * The uncompressed tar stream as the tar reader gets it, bounded where the
 * reader holds what it reads in memory: the headers of an entry, its PAX
 * records and GNU long names.
 *
 * <p>While the reader looks for the next entry ({@link #arm()} to
 * {@link #disarm()}, one {@code getNextEntry} call), every byte it pulls is
 * counted, and more than {@value #MOST} bytes refuse the archive: the
 * headers of one entry, however chained, never hold more. In that time the
 * guard also reads the headers themselves, from the first block boundary
 * after the data the reader has consumed (the caller reads the data of an
 * entry to its end before it asks for the next one, through the reader, so
 * the reader's own idea of the data's length decides). It refuses:</p>
 *
 * <ul>
 *   <li>a PAX header of more than 1 MiB, and a second global one (the reader
 *   keeps global records for the rest of the archive);</li>
 *   <li>PAX records that are not well formed (a blank line, a length that
 *   does not end its record with a line feed), that set an entry's
 *   {@code size} or describe a sparse file ({@code GNU.sparse.*},
 *   {@code SCHILY.*} sparse records), or a {@code path} or
 *   {@code linkpath} of more than {@value #MAX_NAME} bytes;</li>
 *   <li>a GNU long name or long link name of more than {@value #MAX_NAME}
 *   bytes;</li>
 *   <li>an old GNU sparse header.</li>
 * </ul>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class TarHeaderGuard extends FilterInputStream {

    /**
     * Most bytes of the headers of one entry, as the reader pulls them.
     */
    static final int MOST = 1024 * 1024 + 512;

    /**
     * Most bytes of a name or link name.
     */
    static final int MAX_NAME = 4096;

    /**
     * Most bytes of a PAX header.
     */
    private static final int MAX_PAX = 1024 * 1024;

    /**
     * Most bytes of a GNU long name entry: a name and its terminators.
     */
    private static final int MAX_LONG = TarHeaderGuard.MAX_NAME + 512;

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
     * Whether headers are read: until the entry's own header.
     */
    private boolean headers;

    /**
     * Offset of the next header.
     */
    private long next;

    /**
     * Bytes of the current header read so far.
     */
    private int filled;

    /**
     * Type of the extended header whose data is being kept.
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
     * Whether a global PAX header was read.
     */
    private boolean global;

    /**
     * Ctor.
     *
     * @param origin The uncompressed tar stream
     */
    TarHeaderGuard(final InputStream origin) {
        super(origin);
    }

    /**
     * The reader is about to look for the next entry: its headers start at
     * the first block boundary from here.
     */
    void arm() {
        this.armed = true;
        this.pulled = 0L;
        this.headers = true;
        this.next = (this.total + TarHeaderGuard.BLOCK - 1) / TarHeaderGuard.BLOCK
            * TarHeaderGuard.BLOCK;
        this.filled = 0;
        this.data = null;
    }

    /**
     * The reader found the next entry, or the end.
     */
    void disarm() {
        this.armed = false;
        this.headers = false;
        this.data = null;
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
     * Bytes that went by while headers are read.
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
                    this.parsed(this.next + TarHeaderGuard.BLOCK);
                }
            }
        }
    }

    /**
     * A whole header was read.
     *
     * @param after Offset after it
     * @throws IOException When it is refused
     */
    private void parsed(final long after) throws IOException {
        final byte flag = this.header[156];
        final boolean pax = flag == TarConstants.LF_PAX_EXTENDED_HEADER_LC
            || flag == TarConstants.LF_PAX_EXTENDED_HEADER_UC
            || flag == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER;
        final boolean longname = flag == TarConstants.LF_GNUTYPE_LONGNAME
            || flag == TarConstants.LF_GNUTYPE_LONGLINK;
        if (flag == TarConstants.LF_GNUTYPE_SPARSE) {
            throw new StripTopDirectory.Refused("an entry is a sparse file");
        }
        if (pax || longname) {
            final long size = TarHeaderGuard.size(this.header);
            final long most;
            if (pax) {
                most = TarHeaderGuard.MAX_PAX;
            } else {
                most = TarHeaderGuard.MAX_LONG;
            }
            if (size > most) {
                throw new StripTopDirectory.Refused(
                    String.format(
                        "a tar header of type '%c' holds %d bytes, more than %d",
                        (char) flag, size, most
                    )
                );
            }
            if (flag == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER) {
                if (this.global) {
                    throw new StripTopDirectory.Refused("it has a second global PAX header");
                }
                this.global = true;
            }
            this.kind = flag;
            this.end = after + size;
            this.next = after + (size + TarHeaderGuard.BLOCK - 1) / TarHeaderGuard.BLOCK
                * TarHeaderGuard.BLOCK;
            this.data = new ByteArrayOutputStream((int) size);
            if (size == 0L) {
                this.whole();
            }
        } else {
            // The entry's own header, or the end of the archive.
            this.headers = false;
        }
    }

    /**
     * The data of an extended header is whole: check it.
     *
     * @throws IOException When it is refused
     */
    private void whole() throws IOException {
        final byte[] bytes = this.data.toByteArray();
        this.data = null;
        if (this.kind == TarConstants.LF_GNUTYPE_LONGNAME
            || this.kind == TarConstants.LF_GNUTYPE_LONGLINK) {
            int len = bytes.length;
            while (len > 0 && bytes[len - 1] == 0) {
                len -= 1;
            }
            if (len > TarHeaderGuard.MAX_NAME) {
                throw new StripTopDirectory.Refused(
                    String.format(
                        "a GNU long name holds %d bytes, more than %d", len, TarHeaderGuard.MAX_NAME
                    )
                );
            }
        } else {
            TarHeaderGuard.records(bytes);
        }
    }

    /**
     * Check PAX records strictly: each one {@code <length> <key>=<value>\n},
     * the length in bytes, covering the data exactly.
     *
     * @param bytes The records
     * @throws IOException When they are refused
     */
    private static void records(final byte[] bytes) throws IOException {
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
            TarHeaderGuard.record(
                new String(bytes, at + 1, equals - at - 1, StandardCharsets.UTF_8),
                new String(bytes, equals + 1, stop - equals - 1, StandardCharsets.UTF_8),
                stop - equals - 1
            );
            pos += (int) len;
        }
    }

    /**
     * Check one PAX record.
     *
     * @param key Key
     * @param value Value
     * @param bytes Bytes of the value
     * @throws IOException When it is refused
     */
    private static void record(final String key, final String value, final int bytes)
        throws IOException {
        if ("size".equals(key)) {
            throw new StripTopDirectory.Refused("a PAX header sets the size of an entry");
        }
        if (key.startsWith("GNU.sparse.") || key.startsWith("SCHILY.sparse")
            || "SCHILY.filetype".equals(key) && value.contains("sparse")) {
            throw new StripTopDirectory.Refused(
                "a PAX header describes a sparse file (" + key + ")"
            );
        }
        if (("path".equals(key) || "linkpath".equals(key)) && bytes > TarHeaderGuard.MAX_NAME) {
            throw new StripTopDirectory.Refused(
                String.format(
                    "a PAX %s holds %d bytes, more than %d", key, bytes, TarHeaderGuard.MAX_NAME
                )
            );
        }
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
}
