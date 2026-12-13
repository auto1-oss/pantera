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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.http.log.FailureCause;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The storage a cache writer commits one file through: the first copy
 * stored wins. A save is skipped when the file is stored already, and so is
 * the save of a file kept beside it (a checksum sidecar), so a writer that
 * comes late never replaces what clients already get, nor puts a sum of
 * another copy beside it.
 *
 * <p>A writer comes late when its download was not the only one: the slot
 * of the one storing download is given up when its client stops reading or
 * when it times out, and another node has slots of its own. The file is
 * checked right before each save; the {@link Storage} interface has no save
 * that fails when the key is taken, so two saves that start within the same
 * moment can still both write.</p>
 *
 * <p>One instance serves one commit: {@link #saved()} tells whether this
 * writer stored the file, so that the caller queues its artifact event only
 * then.</p>
 *
 * @since 2.2.21
 */
final class FirstCommit extends Storage.Wrap {

    /**
     * The file committed.
     */
    private final Key file;

    /**
     * Whether this writer stored it.
     */
    private final AtomicBoolean stored;

    /**
     * Ctor.
     *
     * @param origin Storage
     * @param file The file committed
     */
    FirstCommit(final Storage origin, final Key file) {
        super(origin);
        this.file = file;
        this.stored = new AtomicBoolean();
    }

    /**
     * A stored file, as storage holds it.
     *
     * @param storage Storage
     * @param key Key
     * @return Content; empty when not stored
     */
    static CompletableFuture<Optional<Content>> stored(final Storage storage, final Key key) {
        return storage.value(key)
            .thenApply(Optional::of)
            .exceptionally(
                err -> {
                    if (new FailureCause(err).root() instanceof ValueNotFoundException) {
                        return Optional.empty();
                    }
                    throw new CompletionException(err);
                }
            );
    }

    /**
     * Whether this writer stored the file.
     *
     * @return True once its save of the file went through; false when it
     *  was skipped or did not happen
     */
    boolean saved() {
        return this.stored.get();
    }

    @Override
    public CompletableFuture<Void> save(final Key key, final Content content) {
        return this.delegate().exists(this.file).thenCompose(
            taken -> {
                final CompletableFuture<Void> res;
                if (taken) {
                    res = CompletableFuture.completedFuture(null);
                } else {
                    res = this.delegate().save(key, content).thenRun(
                        () -> {
                            if (key.string().equals(this.file.string())) {
                                this.stored.set(true);
                            }
                        }
                    );
                }
                return res;
            }
        );
    }
}
