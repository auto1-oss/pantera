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

import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Tar archives written block by block, as no tar writer would write them,
 * and made on demand: a test of a refusal can describe hundreds of
 * megabytes and count how much of it was asked for before the refusal.
 *
 * @since 2.2.21
 */
final class RawTar {

    /**
     * Size of a tar block.
     */
    static final int BLOCK = 512;

    /**
     * Size of the chunks handed out.
     */
    private static final int CHUNK = 64 * 1024;

    /**
     * Bytes handed out so far.
     */
    private final AtomicLong sent = new AtomicLong();

    /**
     * The archive as a body made on demand; what it hands out is counted.
     *
     * @param pieces The archive, piece by piece
     * @return Body
     */
    Flowable<ByteBuffer> body(final Stream<byte[]> pieces) {
        return Flowable.generate(
            () -> pieces.flatMap(RawTar::sliced).iterator(),
            (Iterator<byte[]> iter, io.reactivex.Emitter<ByteBuffer> emitter) -> {
                if (iter.hasNext()) {
                    final byte[] piece = iter.next();
                    this.sent.addAndGet(piece.length);
                    emitter.onNext(ByteBuffer.wrap(piece));
                } else {
                    emitter.onComplete();
                }
            }
        );
    }

    /**
     * A piece in chunks of at most 64 KiB, so that what is read ahead stays
     * small.
     *
     * @param piece Piece
     * @return Chunks
     */
    private static Stream<byte[]> sliced(final byte[] piece) {
        return LongStream.range(0L, Math.max(1L, (piece.length + RawTar.CHUNK - 1L) / RawTar.CHUNK))
            .mapToObj(
                idx -> Arrays.copyOfRange(
                    piece, (int) idx * RawTar.CHUNK,
                    (int) Math.min(piece.length, (idx + 1) * RawTar.CHUNK)
                )
            );
    }

    /**
     * Bytes handed out so far.
     *
     * @return Count
     */
    long sent() {
        return this.sent.get();
    }

    /**
     * A ustar header.
     *
     * @param name Name, cut to 100 bytes
     * @param type Type flag
     * @param size Size field
     * @return Block
     */
    static byte[] header(final String name, final char type, final long size) {
        final byte[] block = new byte[RawTar.BLOCK];
        final byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, block, 0, Math.min(100, bytes.length));
        RawTar.put(block, 100, "0000644");
        RawTar.put(block, 108, "0000000");
        RawTar.put(block, 116, "0000000");
        RawTar.put(block, 124, String.format("%011o", size));
        RawTar.put(block, 136, String.format("%011o", 1_700_000_000L));
        block[156] = (byte) type;
        RawTar.put(block, 257, "ustar");
        block[263] = '0';
        block[264] = '0';
        Arrays.fill(block, 148, 156, (byte) ' ');
        long sum = 0L;
        for (final byte octet : block) {
            sum += octet & 0xFF;
        }
        RawTar.put(block, 148, String.format("%06o", sum));
        block[154] = 0;
        block[155] = ' ';
        return block;
    }

    /**
     * An entry: its header, its data and the padding to a block.
     *
     * @param name Name
     * @param type Type flag
     * @param data Data
     * @return Pieces
     */
    static Stream<byte[]> entry(final String name, final char type, final byte[] data) {
        return Stream.of(
            RawTar.header(name, type, data.length), data,
            new byte[(RawTar.BLOCK - data.length % RawTar.BLOCK) % RawTar.BLOCK]
        );
    }

    /**
     * An entry whose data of one byte value is made on demand.
     *
     * @param name Name
     * @param type Type flag
     * @param fill Byte of the data
     * @param size Size of the data
     * @return Pieces
     */
    static Stream<byte[]> filled(
        final String name, final char type, final byte fill, final long size
    ) {
        return Stream.concat(
            Stream.of(RawTar.header(name, type, size)),
            Stream.concat(
                RawTar.chunks(fill, size),
                Stream.of(new byte[(int) ((RawTar.BLOCK - size % RawTar.BLOCK) % RawTar.BLOCK)])
            )
        );
    }

    /**
     * Data of one byte value, in chunks made on demand.
     *
     * @param fill Byte
     * @param size Size
     * @return Chunks
     */
    static Stream<byte[]> chunks(final byte fill, final long size) {
        return LongStream.range(0L, (size + RawTar.CHUNK - 1) / RawTar.CHUNK).mapToObj(
            idx -> {
                final byte[] chunk = new byte[
                    (int) Math.min(RawTar.CHUNK, size - idx * RawTar.CHUNK)
                ];
                Arrays.fill(chunk, fill);
                return chunk;
            }
        );
    }

    /**
     * The end of an archive: two empty blocks.
     *
     * @return Pieces
     */
    static Stream<byte[]> end() {
        return Stream.<byte[]>of(new byte[RawTar.BLOCK * 2]);
    }

    /**
     * A PAX record.
     *
     * @param key Key
     * @param value Value
     * @return {@code <length> <key>=<value>\n}
     */
    static String record(final String key, final String value) {
        final String body = " " + key + "=" + value + "\n";
        final int size = body.getBytes(StandardCharsets.UTF_8).length;
        int len = size;
        while (String.valueOf(len).length() + size != len) {
            len = String.valueOf(len).length() + size;
        }
        return len + body;
    }

    /**
     * Concatenate pieces.
     *
     * @param parts Parts
     * @return Pieces
     */
    @SafeVarargs
    static Stream<byte[]> of(final Stream<byte[]>... parts) {
        Stream<byte[]> res = Stream.empty();
        for (final Stream<byte[]> part : parts) {
            res = Stream.concat(res, part);
        }
        return res;
    }

    private static void put(final byte[] block, final int off, final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, block, off, bytes.length);
    }
}
