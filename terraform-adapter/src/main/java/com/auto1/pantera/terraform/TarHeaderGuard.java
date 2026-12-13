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
 * The uncompressed tar stream as the tar reader gets it, with every header
 * checked before the reader sees it: the reader holds the data of an
 * extended header (PAX records, a GNU long name or long link) in memory
 * whole, so such a header of more than {@value #CAP} bytes is refused, and
 * so are headers whose framing this guard cannot follow (an old GNU sparse
 * file, a PAX {@code size} record).
 *
 * <p>The guard follows the tar framing itself: a 512-byte header, then the
 * size its header gives, rounded up to 512 bytes, of data. It reads the type
 * flag and the size (octal or base-256) of every header, and nothing else
 * of the stream; the data of an extended header is kept only to find a
 * {@code size} record in it, and is at most {@value #CAP} bytes.</p>
 *
 * @since 2.2.21
 */
final class TarHeaderGuard extends FilterInputStream {

    /**
     * Most bytes of an extended header.
     */
    static final int CAP = 1024 * 1024;

    /**
     * Size of a tar block.
     */
    private static final int BLOCK = 512;

    /**
     * Offset of the size field in a header.
     */
    private static final int SIZE_AT = 124;

    /**
     * Length of the size field.
     */
    private static final int SIZE_LEN = 12;

    /**
     * Offset of the type flag in a header.
     */
    private static final int FLAG_AT = 156;

    /**
     * The header being read.
     */
    private final byte[] header;

    /**
     * Most bytes of an extended header.
     */
    private final long cap;

    /**
     * Bytes of the current header read so far.
     */
    private int filled;

    /**
     * Bytes of data, padding included, before the next header.
     */
    private long data;

    /**
     * Bytes of the data that are the records of a PAX header, still to come.
     */
    private long records;

    /**
     * The records of the PAX header being read.
     */
    private ByteArrayOutputStream pax;

    /**
     * Ctor.
     *
     * @param origin The uncompressed tar stream
     */
    TarHeaderGuard(final InputStream origin) {
        this(origin, TarHeaderGuard.CAP);
    }

    /**
     * Ctor.
     *
     * @param origin The uncompressed tar stream
     * @param cap Most bytes of an extended header
     */
    TarHeaderGuard(final InputStream origin, final long cap) {
        super(origin);
        this.header = new byte[TarHeaderGuard.BLOCK];
        this.cap = cap;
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
        int res = 0;
        if (len > 0) {
            if (this.data > 0L) {
                res = super.read(buf, off, (int) Math.min(len, this.data));
                if (res > 0) {
                    this.data -= res;
                    this.kept(buf, off, res);
                }
            } else {
                res = super.read(
                    buf, off, Math.min(len, TarHeaderGuard.BLOCK - this.filled)
                );
                if (res > 0) {
                    System.arraycopy(buf, off, this.header, this.filled, res);
                    this.filled += res;
                    if (this.filled == TarHeaderGuard.BLOCK) {
                        this.filled = 0;
                        this.parsed();
                    }
                }
            }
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
        // Not supported: the framing is read once.
    }

    @Override
    public void reset() throws IOException {
        throw new IOException("mark/reset is not supported");
    }

    /**
     * A whole header was read: check it and set the data that follows.
     *
     * @throws IOException When the header is refused
     */
    private void parsed() throws IOException {
        final byte flag = this.header[TarHeaderGuard.FLAG_AT];
        final long size;
        try {
            size = TarUtils.parseOctalOrBinary(
                this.header, TarHeaderGuard.SIZE_AT, TarHeaderGuard.SIZE_LEN
            );
        } catch (final IllegalArgumentException err) {
            throw new StripTopDirectory.Refused(
                "the archive cannot be read: a tar header has no valid size", err
            );
        }
        if (size < 0L) {
            throw new StripTopDirectory.Refused(
                "the archive cannot be read: a tar header has a negative size"
            );
        }
        if (flag == TarConstants.LF_GNUTYPE_SPARSE) {
            throw new StripTopDirectory.Refused("an entry is a sparse file");
        }
        final boolean pax = flag == TarConstants.LF_PAX_EXTENDED_HEADER_LC
            || flag == TarConstants.LF_PAX_EXTENDED_HEADER_UC
            || flag == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER;
        final boolean extended = pax || flag == TarConstants.LF_GNUTYPE_LONGNAME
            || flag == TarConstants.LF_GNUTYPE_LONGLINK;
        if (extended && size > this.cap) {
            throw new StripTopDirectory.Refused(
                String.format(
                    "a tar header of type '%c' holds %d bytes, more than %d",
                    (char) flag, size, this.cap
                )
            );
        }
        this.data = (size + TarHeaderGuard.BLOCK - 1) / TarHeaderGuard.BLOCK
            * TarHeaderGuard.BLOCK;
        if (pax && size > 0L) {
            this.records = size;
            this.pax = new ByteArrayOutputStream((int) size);
        } else {
            this.records = 0L;
            this.pax = null;
        }
    }

    /**
     * Keep the bytes of PAX records that went by; once they are whole, look
     * for a {@code size} record.
     *
     * @param buf Buffer
     * @param off Offset
     * @param len Bytes read
     * @throws IOException When a record sets the size of an entry
     */
    private void kept(final byte[] buf, final int off, final int len) throws IOException {
        if (this.pax != null && this.records > 0L) {
            final int take = (int) Math.min(len, this.records);
            this.pax.write(buf, off, take);
            this.records -= take;
            if (this.records == 0L) {
                final byte[] text = this.pax.toByteArray();
                this.pax = null;
                TarHeaderGuard.sized(text);
            }
        }
    }

    /**
     * Refuse PAX records that set the size of an entry: the tar reader would
     * read another amount of data than the header's size field says, and
     * the framing of this guard would no longer be the reader's. An archive
     * this repository serves is far below the 8 GiB a size field holds.
     * Records are read as the tar reader reads them; where they are
     * malformed the reader fails on them too.
     *
     * @param text The records, {@code <length> <key>=<value>\n} each, the
     *  length in bytes
     * @throws IOException When a record sets the size
     */
    private static void sized(final byte[] text) throws IOException {
        final byte[] key = "size=".getBytes(StandardCharsets.US_ASCII);
        int pos = 0;
        while (pos < text.length && text[pos] != '\n') {
            int len = 0;
            int at = pos;
            while (at < text.length && text[at] >= '0' && text[at] <= '9' && len < text.length) {
                len = len * 10 + text[at] - '0';
                at += 1;
            }
            if (at >= text.length || text[at] != ' ' || len <= at - pos) {
                break;
            }
            final int from = at + 1;
            boolean match = from + key.length <= text.length;
            for (int idx = 0; match && idx < key.length; idx += 1) {
                match = text[from + idx] == key[idx];
            }
            if (match) {
                throw new StripTopDirectory.Refused("a PAX header sets the size of an entry");
            }
            pos += len;
        }
    }
}
