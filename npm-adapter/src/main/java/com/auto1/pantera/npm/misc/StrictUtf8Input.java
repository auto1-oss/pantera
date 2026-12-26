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
package com.auto1.pantera.npm.misc;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Passes bytes through unchanged and records whether all of them are plain
 * UTF-8: well-formed by the Unicode table of well-formed byte sequences (no
 * overlong form, no encoded surrogate, nothing past U+10FFFF, exactly the
 * sequences the JDK's strict decoder accepts), no NUL byte and no leading
 * byte order mark.
 *
 * <p>Such bytes decode to the same text whoever decodes them, so
 * {@link AbbreviatedMetadataStream} may hand them to Jackson's byte parser
 * instead of decoding them through a Reader. Anything else (malformed bytes
 * the Reader replaces with U+FFFD, UTF-16 or UTF-32 text Jackson would
 * detect by its NUL bytes, a byte order mark) is left to the Reader.</p>
 *
 * <p>A sequence still open when reading stops counts against the bytes only
 * once the end of the stream was read: a parser that stops after the root
 * JSON object never reads the rest.</p>
 *
 * @since 2.2.21
 */
final class StrictUtf8Input extends FilterInputStream {

    /**
     * Byte order mark in UTF-8.
     */
    private static final int[] BOM = {0xEF, 0xBB, 0xBF};

    /**
     * Bytes read so far, counted up to the length of {@link #BOM} only.
     */
    private int position;

    /**
     * Leading bytes that matched {@link #BOM}.
     */
    private int bom;

    /**
     * Continuation bytes the current sequence still needs.
     */
    private int pending;

    /**
     * Lowest value the next continuation byte may take.
     */
    private int low;

    /**
     * Highest value the next continuation byte may take.
     */
    private int high;

    /**
     * Whether every byte so far is plain UTF-8.
     */
    private boolean plain;

    /**
     * Ctor.
     *
     * @param origin Bytes to check
     */
    StrictUtf8Input(final InputStream origin) {
        super(origin);
        this.plain = true;
    }

    /**
     * Whether every byte read so far is plain UTF-8.
     *
     * @return False once a byte was not
     */
    boolean plain() {
        return this.plain;
    }

    @Override
    public int read() throws IOException {
        final int value = this.in.read();
        if (value == -1) {
            this.end();
        } else {
            this.check(value);
        }
        return value;
    }

    @Override
    public int read(final byte[] bytes, final int off, final int len) throws IOException {
        final int count = this.in.read(bytes, off, len);
        if (count == -1) {
            this.end();
        } else {
            int idx = off;
            final int end = off + count;
            while (this.plain && idx < end) {
                final int value = bytes[idx];
                if (value > 0 && this.pending == 0 && this.position == StrictUtf8Input.BOM.length) {
                    idx += 1;
                } else {
                    this.check(value & 0xFF);
                    idx += 1;
                }
            }
        }
        return count;
    }

    @Override
    public long skip(final long count) throws IOException {
        final byte[] buf = new byte[(int) Math.min(count, 8192L)];
        long skipped = 0L;
        while (skipped < count) {
            final int read = this.read(buf, 0, (int) Math.min(buf.length, count - skipped));
            if (read == -1) {
                break;
            }
            skipped += read;
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public synchronized void mark(final int limit) {
        // Not supported: a reset would read bytes twice.
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    /**
     * Check one byte.
     *
     * @param value Byte, 0 to 255
     */
    private void check(final int value) {
        if (this.position < StrictUtf8Input.BOM.length) {
            if (this.bom == this.position && value == StrictUtf8Input.BOM[this.position]) {
                this.bom += 1;
                if (this.bom == StrictUtf8Input.BOM.length) {
                    this.plain = false;
                }
            }
            this.position += 1;
        }
        if (this.pending > 0) {
            if (value < this.low || value > this.high) {
                this.plain = false;
            }
            this.pending -= 1;
            this.low = 0x80;
            this.high = 0xBF;
        } else if (value == 0x00) {
            this.plain = false;
        } else if (value >= 0x80) {
            this.lead(value);
        }
    }

    /**
     * Start a multi-byte sequence, or reject a byte that cannot lead one.
     *
     * @param value Byte from 0x80 to 0xFF
     */
    private void lead(final int value) {
        if (value >= 0xC2 && value <= 0xDF) {
            this.expect(1, 0x80, 0xBF);
        } else if (value == 0xE0) {
            this.expect(2, 0xA0, 0xBF);
        } else if (value == 0xED) {
            this.expect(2, 0x80, 0x9F);
        } else if (value >= 0xE1 && value <= 0xEF) {
            this.expect(2, 0x80, 0xBF);
        } else if (value == 0xF0) {
            this.expect(3, 0x90, 0xBF);
        } else if (value >= 0xF1 && value <= 0xF3) {
            this.expect(3, 0x80, 0xBF);
        } else if (value == 0xF4) {
            this.expect(3, 0x80, 0x8F);
        } else {
            this.plain = false;
        }
    }

    /**
     * Expect continuation bytes; the first one within a narrower range.
     *
     * @param count Continuation bytes
     * @param first Lowest value of the first one
     * @param last Highest value of the first one
     */
    private void expect(final int count, final int first, final int last) {
        this.pending = count;
        this.low = first;
        this.high = last;
    }

    /**
     * The end of the stream was read: a sequence still open is cut.
     */
    private void end() {
        if (this.pending > 0) {
            this.plain = false;
        }
    }
}
