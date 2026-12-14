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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The storage a cache writer commits one file through: the first copy
 * stored wins.
 *
 * <ul>
 *   <li>The save of the file is skipped when the file is stored already;
 *   then this commit stored nothing ({@link #saved()} is false).</li>
 *   <li>The save of any other key (a checksum sidecar) waits for that
 *   decision: it goes in once this commit stored the file, and never when
 *   it did not. So a sum beside a file is always the sum of that file,
 *   whatever order the writer saves in.</li>
 *   <li>A delete (the writer's rollback after a failed save) removes only
 *   keys this commit saved: a writer that came late never deletes what the
 *   first one stored.</li>
 * </ul>
 *
 * <p>A writer comes late when its download was not the only one: the slot
 * of the one storing download is given up when its client stops reading or
 * when it times out, and another node has slots of its own. The file is
 * checked right before it is saved; the {@link Storage} interface has no
 * save that fails when the key is taken, so two saves that start within the
 * same moment can still both write.</p>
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
     * Saves waiting for the decision on the file, in order.
     */
    private final Queue<Map.Entry<Key, Content>> waiting;

    /**
     * Keys this commit saved.
     */
    private final Set<String> mine;

    /**
     * Decision on the file: empty until made, then whether this commit
     * stored it.
     */
    private volatile Optional<Boolean> decided;

    /**
     * Ctor.
     *
     * @param origin Storage
     * @param file The file committed
     */
    FirstCommit(final Storage origin, final Key file) {
        super(origin);
        this.file = file;
        this.waiting = new ConcurrentLinkedQueue<>();
        this.mine = ConcurrentHashMap.newKeySet();
        this.decided = Optional.empty();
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
        return this.mine.contains(this.file.string());
    }

    @Override
    public CompletableFuture<Void> save(final Key key, final Content content) {
        final CompletableFuture<Void> res;
        if (key.string().equals(this.file.string())) {
            res = this.delegate().exists(this.file).thenCompose(
                taken -> {
                    final CompletableFuture<Void> stored;
                    if (taken) {
                        this.decided = Optional.of(false);
                        this.waiting.clear();
                        stored = CompletableFuture.completedFuture(null);
                    } else {
                        stored = this.own(key, content).thenCompose(
                            none -> {
                                this.decided = Optional.of(true);
                                return this.waited();
                            }
                        );
                    }
                    return stored;
                }
            );
        } else if (this.decided.isEmpty()) {
            this.waiting.add(Map.entry(key, content));
            res = CompletableFuture.completedFuture(null);
        } else if (this.decided.get()) {
            res = this.own(key, content);
        } else {
            res = CompletableFuture.completedFuture(null);
        }
        return res;
    }

    @Override
    public CompletableFuture<Void> delete(final Key key) {
        final CompletableFuture<Void> res;
        if (this.mine.remove(key.string())) {
            res = this.delegate().delete(key);
        } else {
            res = CompletableFuture.completedFuture(null);
        }
        return res;
    }

    /**
     * Save a key as this commit's own.
     *
     * @param key Key
     * @param content Content
     * @return Completion
     */
    private CompletableFuture<Void> own(final Key key, final Content content) {
        return this.delegate().save(key, content).thenRun(() -> this.mine.add(key.string()));
    }

    /**
     * Save what waited for the file, one after the other.
     *
     * @return Completion
     */
    private CompletableFuture<Void> waited() {
        final List<Map.Entry<Key, Content>> saves = new ArrayList<>(1);
        for (Map.Entry<Key, Content> one = this.waiting.poll(); one != null;
            one = this.waiting.poll()) {
            saves.add(one);
        }
        CompletableFuture<Void> res = CompletableFuture.completedFuture(null);
        for (final Map.Entry<Key, Content> one : saves) {
            res = res.thenCompose(none -> this.own(one.getKey(), one.getValue()));
        }
        return res;
    }
}
