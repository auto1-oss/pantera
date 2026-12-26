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
import com.auto1.pantera.asto.memory.InMemoryStorage;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link FirstCommit}: the first copy stored wins, with the sum
 * beside it.
 *
 * @since 2.2.21
 */
final class FirstCommitTest {

    /**
     * The file committed.
     */
    private static final Key FILE = new Key.From("providers/example/demo/1.0.0/demo.zip");

    /**
     * The sum kept beside it.
     */
    private static final Key SUM = new Key.From("providers/example/demo/1.0.0/demo.zip.sha256");

    @Test
    void sumWaitsForTheFile() {
        final Storage storage = new InMemoryStorage();
        final FirstCommit commit = new FirstCommit(storage, FirstCommitTest.FILE);
        commit.save(FirstCommitTest.SUM, FirstCommitTest.text("our sum")).join();
        MatcherAssert.assertThat(
            "the sum is not stored before the file",
            FirstCommitTest.read(storage, FirstCommitTest.SUM), new IsEqual<>(Optional.empty())
        );
        // Another writer stores its copy now, between our sum and our file.
        storage.save(FirstCommitTest.FILE, FirstCommitTest.text("their file")).join();
        storage.save(FirstCommitTest.SUM, FirstCommitTest.text("their sum")).join();
        commit.save(FirstCommitTest.FILE, FirstCommitTest.text("our file")).join();
        MatcherAssert.assertThat(
            "their file stays",
            FirstCommitTest.read(storage, FirstCommitTest.FILE),
            new IsEqual<>(Optional.of("their file"))
        );
        MatcherAssert.assertThat(
            "with their sum",
            FirstCommitTest.read(storage, FirstCommitTest.SUM),
            new IsEqual<>(Optional.of("their sum"))
        );
        MatcherAssert.assertThat("we stored nothing", commit.saved(), new IsEqual<>(false));
    }

    @Test
    void sumFollowsTheFileStored() {
        final Storage storage = new InMemoryStorage();
        final FirstCommit commit = new FirstCommit(storage, FirstCommitTest.FILE);
        commit.save(FirstCommitTest.SUM, FirstCommitTest.text("our sum")).join();
        commit.save(FirstCommitTest.FILE, FirstCommitTest.text("our file")).join();
        MatcherAssert.assertThat(
            "the file is stored",
            FirstCommitTest.read(storage, FirstCommitTest.FILE),
            new IsEqual<>(Optional.of("our file"))
        );
        MatcherAssert.assertThat(
            "and its sum",
            FirstCommitTest.read(storage, FirstCommitTest.SUM),
            new IsEqual<>(Optional.of("our sum"))
        );
        MatcherAssert.assertThat("by us", commit.saved(), new IsEqual<>(true));
        commit.save(
            new Key.From(FirstCommitTest.FILE.string() + ".sha512"), FirstCommitTest.text("late")
        ).join();
        MatcherAssert.assertThat(
            "a sum saved after the file goes in at once",
            FirstCommitTest.read(storage, new Key.From(FirstCommitTest.FILE.string() + ".sha512")),
            new IsEqual<>(Optional.of("late"))
        );
    }

    @Test
    void rollbackDeletesOnlyWhatThisCommitSaved() {
        final Storage storage = new InMemoryStorage();
        storage.save(FirstCommitTest.FILE, FirstCommitTest.text("their file")).join();
        storage.save(FirstCommitTest.SUM, FirstCommitTest.text("their sum")).join();
        final FirstCommit late = new FirstCommit(storage, FirstCommitTest.FILE);
        late.save(FirstCommitTest.SUM, FirstCommitTest.text("our sum")).join();
        late.save(FirstCommitTest.FILE, FirstCommitTest.text("our file")).join();
        // The cache writer rolls back what it thinks it wrote.
        late.delete(FirstCommitTest.SUM).join();
        late.delete(FirstCommitTest.FILE).join();
        MatcherAssert.assertThat(
            "their file stays",
            FirstCommitTest.read(storage, FirstCommitTest.FILE),
            new IsEqual<>(Optional.of("their file"))
        );
        MatcherAssert.assertThat(
            "and their sum",
            FirstCommitTest.read(storage, FirstCommitTest.SUM),
            new IsEqual<>(Optional.of("their sum"))
        );
        final Storage empty = new InMemoryStorage();
        final FirstCommit first = new FirstCommit(empty, FirstCommitTest.FILE);
        first.save(FirstCommitTest.FILE, FirstCommitTest.text("our file")).join();
        first.delete(FirstCommitTest.FILE).join();
        MatcherAssert.assertThat(
            "what this commit stored it may take back",
            FirstCommitTest.read(empty, FirstCommitTest.FILE), new IsEqual<>(Optional.empty())
        );
    }

    private static Content text(final String text) {
        return new Content.From(text.getBytes(StandardCharsets.UTF_8));
    }

    private static Optional<String> read(final Storage storage, final Key key) {
        final Optional<String> res;
        if (storage.exists(key).join()) {
            res = Optional.of(
                new String(storage.value(key).join().asBytes(), StandardCharsets.UTF_8)
            );
        } else {
            res = Optional.empty();
        }
        return res;
    }
}
