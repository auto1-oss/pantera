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
package com.auto1.pantera.asto.fs;

import com.auto1.pantera.PanteraException;
import com.auto1.pantera.asto.PanteraIOException;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.ListPage;
import com.auto1.pantera.asto.ListResult;
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.OneTimePublisher;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.UnderLockOperation;
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.asto.ext.CompletableFutureSupport;
import com.auto1.pantera.asto.lock.storage.StorageLock;
import com.auto1.pantera.asto.log.EcsLogger;
import com.auto1.pantera.asto.metrics.StorageMetricsCollector;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.cqfn.rio.file.File;

/**
 * Simple storage, in files.
 *
 * @since 0.1
 */
public final class FileStorage implements Storage {

    /**
     * Attempts to create an upload's temp file while deletes prune the
     * empty temp directory.
     */
    private static final int RESERVE_ATTEMPTS = 10;

    /**
     * Where we keep the data.
     */
    private final Path dir;

    /**
     * Storage string identifier (name and path).
     */
    private final String id;

    /**
     * Ctor.
     * @param path The path to the dir
     * @param nothing Just for compatibility
     * @deprecated Use {@link FileStorage#FileStorage(Path)} ctor instead.
     */
    @Deprecated
    public FileStorage(final Path path, final Object nothing) { // NOPMD UnusedFormalParameter - deprecated overload; 'nothing' kept solely to disambiguate from the primary ctor for binary compatibility
        this(path);
    }

    /**
     * Ctor.
     * @param path The path to the dir
     */
    public FileStorage(final Path path) {
        this.dir = path;
        this.id = String.format("FS: %s", this.dir.toString());
    }

    @Override
    public CompletableFuture<Boolean> exists(final Key key) {
        final long startNs = System.nanoTime();
        return this.keyPath(key).thenApplyAsync(
            path -> Files.exists(path) && !Files.isDirectory(path)
        ).whenComplete((result, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            StorageMetricsCollector.record(
                "exists",
                durationNs,
                throwable == null,
                this.id
            );
        });
    }

    @Override
    public CompletableFuture<Collection<Key>> list(final Key prefix) {
        final long startNs = System.nanoTime();
        return this.keyPath(prefix).thenApplyAsync(
            path -> {
                Collection<Key> keys;
                if (Files.exists(path)) {
                    final int dirnamelen;
                    if (Key.ROOT.equals(prefix)) {
                        dirnamelen = path.toString().length() + 1;
                    } else {
                        dirnamelen = path.toString().length() - prefix.string().length();
                    }
                    try {
                        keys = Files.walk(path)
                            .filter(Files::isRegularFile)
                            .map(Path::toString)
                            .map(p -> p.substring(dirnamelen))
                            .map(
                                s -> s.split(
                                    FileSystems.getDefault().getSeparator().replace("\\", "\\\\")
                                )
                            )
                            .map(Key.From::new)
                            .sorted(Comparator.comparing(Key.From::string))
                            .collect(Collectors.toList());
                    } catch (final NoSuchFileException nsfe) {
                        // Handle race condition: directory was deleted between exists() check and walk()
                        // Treat as empty directory to avoid breaking callers
                        EcsLogger.debug("com.auto1.pantera.asto")
                            .message("Directory disappeared during list operation")
                            .eventCategory("file")
                            .eventAction("list_keys")
                            .eventOutcome("success")
                            .field("file.path", path.toString())
                            .field("log.source", "application")
                            .log();
                        keys = Collections.emptyList();
                    } catch (final IOException iex) {
                        throw new PanteraIOException(iex);
                    }
                } else {
                    keys = Collections.emptyList();
                }
                EcsLogger.debug("com.auto1.pantera.asto")
                    .message("Found " + keys.size() + " objects by prefix: " + prefix.string())
                    .eventCategory("file")
                    .eventAction("list_keys")
                    .eventOutcome("success")
                    .field("file.path", path.toString())
                    .field("file.directory", this.dir.toString())
                    .field("log.source", "application")
                    .log();
                return keys;
            }
        ).whenComplete((result, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            StorageMetricsCollector.record(
                "list",
                durationNs,
                throwable == null,
                this.id
            );
        });
    }

    @Override
    public CompletableFuture<ListResult> list(final Key prefix, final String delimiter) {
        return this.keyPath(prefix).thenApplyAsync(
            path -> {
                if (!Files.exists(path)) {
                    EcsLogger.debug("com.auto1.pantera.asto")
                        .message("Path does not exist for prefix: " + prefix.string())
                        .eventCategory("file")
                        .eventAction("list_hierarchical")
                        .eventOutcome("success")
                        .field("file.path", path.toString())
                        .field("log.source", "application")
                        .log();
                    return ListResult.EMPTY;
                }

                if (!Files.isDirectory(path)) {
                    EcsLogger.debug("com.auto1.pantera.asto")
                        .message("Path is not a directory for prefix: " + prefix.string())
                        .eventCategory("file")
                        .eventAction("list_hierarchical")
                        .eventOutcome("success")
                        .field("file.path", path.toString())
                        .field("log.source", "application")
                        .log();
                    return ListResult.EMPTY;
                }
                
                final Collection<Key> files = new ArrayList<>();
                final Collection<Key> directories = new LinkedHashSet<>();
                final String separator = FileSystems.getDefault().getSeparator();
                
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                    for (final Path entry : stream) {
                        final String fileName = entry.getFileName().toString();
                        
                        // Build the key relative to storage root
                        final Key entryKey;
                        if (Key.ROOT.equals(prefix) || prefix.string().isEmpty()) {
                            entryKey = new Key.From(fileName.split(separator.replace("\\", "\\\\")));
                        } else {
                            final String[] prefixParts = prefix.string().split("/");
                            final String[] nameParts = fileName.split(separator.replace("\\", "\\\\"));
                            final String[] combined = new String[prefixParts.length + nameParts.length];
                            System.arraycopy(prefixParts, 0, combined, 0, prefixParts.length);
                            System.arraycopy(nameParts, 0, combined, prefixParts.length, nameParts.length);
                            entryKey = new Key.From(combined);
                        }
                        
                        if (Files.isDirectory(entry)) {
                            // Add trailing delimiter to indicate directory
                            final String dirKeyStr = entryKey.string().endsWith("/") 
                                ? entryKey.string() 
                                : entryKey.string() + "/";
                            directories.add(new Key.From(dirKeyStr));
                        } else if (Files.isRegularFile(entry)) {
                            files.add(entryKey);
                        }
                    }
                } catch (final IOException iex) {
                    throw new PanteraIOException(iex);
                }

                EcsLogger.debug("com.auto1.pantera.asto")
                    .message("Hierarchical list completed for prefix '" + prefix.string() + "' (" + files.size() + " files, " + directories.size() + " directories)")
                    .eventCategory("file")
                    .eventAction("list_hierarchical")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();

                return new ListResult.Simple(files, new ArrayList<>(directories));
            }
        );
    }

    @Override
    public CompletableFuture<Void> save(final Key key, final Content content) {
        final long startNs = System.nanoTime();
        // Validate root key is not supported
        if (Key.ROOT.string().equals(key.string())) {
            return new CompletableFutureSupport.Failed<Void>(
                new PanteraIOException("Unable to save to root")
            ).get();
        }

        final CompletableFuture<Void> result = this.keyPath(key).thenApplyAsync(
            path ->  {
                // Ensure target directory exists
                final Path parent = path.getParent();
                if (parent != null) {
                    try {
                        new ParentDirs(parent).create();
                    } catch (final IOException iex) {
                        throw new PanteraIOException(iex);
                    }
                }
                // Create temp file in .tmp directory at storage root to avoid filename length issues
                // Using parent directory could still exceed 255-byte limit if parent path is long
                final Path tmp;
                try {
                    tmp = FileStorage.reserveTmp(this.dir.resolve(".tmp"));
                } catch (final IOException iex) {
                    throw new PanteraIOException(iex);
                }
                return ImmutablePair.of(path, tmp);
            }
        ).thenCompose(
            pair -> {
                final Path path = pair.getKey();
                final Path tmp = pair.getValue();
                return new File(tmp).write(
                    new OneTimePublisher<>(content),
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                ).thenCompose(
                    nothing -> FileStorage.move(tmp, path)
                ).handleAsync(
                    (nothing, throwable) -> {
                        tmp.toFile().delete();
                        if (throwable == null) {
                            return null;
                        } else {
                            throw new PanteraIOException(throwable);
                        }
                    }
                );
            }
        );
        return result.whenComplete((res, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            final long sizeBytes = content.size().orElse(-1L);
            if (sizeBytes > 0) {
                StorageMetricsCollector.record(
                    "save",
                    durationNs,
                    throwable == null,
                    this.id,
                    sizeBytes
                );
            } else {
                StorageMetricsCollector.record(
                    "save",
                    durationNs,
                    throwable == null,
                    this.id
                );
            }
        });
    }

    @Override
    public CompletableFuture<Void> move(final Key source, final Key destination) {
        final long startNs = System.nanoTime();
        return this.keyPath(source).thenCompose(
            src -> this.keyPath(destination).thenApply(dst -> ImmutablePair.of(src, dst))
        ).thenCompose(pair -> FileStorage.move(pair.getKey(), pair.getValue()))
        .whenComplete((result, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            StorageMetricsCollector.record(
                "move",
                durationNs,
                throwable == null,
                this.id
            );
        });
    }

    @Override
    public CompletableFuture<Void> deleteEmptyDirectories(final Key prefix) {
        return this.keyPath(prefix).thenAcceptAsync(
            path -> new EmptyDirs(this.dir).pruneTree(path)
        );
    }

    @Override
    public CompletableFuture<ListPage> listPage(
        final Key prefix, final Optional<String> after, final int limit
    ) {
        final long startNs = System.nanoTime();
        return this.keyPath(prefix).thenApplyAsync(
            path -> new SortedKeyWalk(path, prefix).page(after, limit)
        ).whenComplete(
            (result, throwable) -> StorageMetricsCollector.record(
                "list_page", System.nanoTime() - startNs, throwable == null, this.id
            )
        );
    }

    @Override
    public CompletableFuture<Void> deleteBatch(final Collection<Key> keys) {
        final long startNs = System.nanoTime();
        final Collection<Key> batch = new ArrayList<>(keys);
        return CompletableFuture.runAsync(
            () -> {
                final Collection<Path> files = new ArrayList<>(batch.size());
                for (final Key key : batch) {
                    files.add(this.contained(key));
                }
                new BatchFileDelete(this.dir).delete(files);
            }
        ).whenComplete(
            (result, throwable) -> StorageMetricsCollector.record(
                "delete_batch", System.nanoTime() - startNs, throwable == null, this.id
            )
        );
    }

    @Override
    public CompletableFuture<Void> delete(final Key key) {
        final long startNs = System.nanoTime();
        return this.keyPath(key).thenAcceptAsync(
            path -> {
                if (Files.exists(path) && !Files.isDirectory(path)) {
                    try {
                        Files.delete(path);
                        new EmptyDirs(this.dir).pruneUp(path.getParent());
                    } catch (final IOException iex) {
                        throw new PanteraIOException(iex);
                    }
                } else {
                    throw new ValueNotFoundException(key);
                }
            }
        ).whenComplete((result, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            StorageMetricsCollector.record(
                "delete",
                durationNs,
                throwable == null,
                this.id
            );
        });
    }

    @Override
    public CompletableFuture<? extends Meta> metadata(final Key key) {
        return this.keyPath(key).thenApplyAsync(
            path -> {
                final BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(path, BasicFileAttributes.class);
                } catch (final NoSuchFileException fex) {
                    throw new ValueNotFoundException(key, fex);
                } catch (final IOException iox) {
                    throw new PanteraIOException(iox);
                }
                return new FileMeta(attrs);
            }
        );
    }

    @Override
    public CompletableFuture<Content> value(final Key key) {
        final long startNs = System.nanoTime();
        final CompletableFuture<Content> res;
        if (Key.ROOT.string().equals(key.string())) {
            res = new CompletableFutureSupport.Failed<Content>(
                new PanteraIOException("Unable to load from root")
            ).get();
        } else {
            // The attributes read for the size also hold the modification
            // time: the content carries it, so serving the file with a
            // Last-Modified header costs no second read.
            res = this.metadata(key).thenCompose(
                meta -> {
                    final long size = meta.read(Meta.OP_SIZE).orElseThrow(
                        () -> new PanteraException(
                            String.format("Size is not available for '%s' key", key.string())
                        )
                    );
                    return this.keyPath(key).thenApply(
                        path -> new Content.OneTime(
                            new Content.From(
                                Optional.of(size),
                                new File(path).content(),
                                meta.read(Meta.OP_UPDATED_AT).map(Instant.class::cast)
                            )
                        )
                    );
                }
            );
        }
        return res.whenComplete((content, throwable) -> {
            final long durationNs = System.nanoTime() - startNs;
            if (content != null) {
                final long sizeBytes = content.size().orElse(-1L);
                if (sizeBytes > 0) {
                    StorageMetricsCollector.record(
                        "value",
                        durationNs,
                        throwable == null,
                        this.id,
                        sizeBytes
                    );
                } else {
                    StorageMetricsCollector.record(
                        "value",
                        durationNs,
                        throwable == null,
                        this.id
                    );
                }
            } else {
                StorageMetricsCollector.record(
                    "value",
                    durationNs,
                    throwable == null,
                    this.id
                );
            }
        });
    }

    @Override
    public <T> CompletionStage<T> exclusively(
        final Key key,
        final Function<Storage, CompletionStage<T>> operation
    ) {
        return new UnderLockOperation<>(new StorageLock(this, key), operation).perform(this);
    }

    @Override
    public String identifier() {
        return this.id;
    }

    /**
     * Returns the on-disk path of the artifact under {@code key}.
     *
     * <p>The returned path is the storage-managed location — callers MUST
     * treat it as read-only and MUST NOT delete it. The path is computed
     * via the same mapping used by {@link #save(Key, Content)} and friends
     * (i.e. {@code dir.resolve(key.string())}); race-handling is the
     * caller's responsibility (file may be evicted between lookup and
     * read).</p>
     *
     * @param key Artifact key
     * @return Storage-owned path for this key
     * @since 2.2.0
     */
    @Override
    public Optional<Path> pathFor(final Key key) {
        return Optional.of(this.dir.resolve(key.string()));
    }

    /**
     * Moves file from source path to destination.
     *
     * @param source Source path.
     * @param dest Destination path.
     * @return Completion of moving file.
     */
    /**
     * Create a fresh, empty temp file under {@code tmpDir}. A delete removes
     * {@code tmpDir} when it is empty ({@link EmptyDirs#pruneUp}); once the
     * file exists the directory is not empty, so a delete running at the same
     * time cannot remove it under the upload. The short window between
     * creating the directory and the file is retried. A delete in that window
     * shows up as a file-system error: a missing directory on Linux, an
     * invalid argument on macOS, or, from {@link Files#createDirectories},
     * a directory that exists and then does not.
     * @param tmpDir Temp directory
     * @return The temp file
     * @throws IOException On a file-system error
     */
    private static Path reserveTmp(final Path tmpDir) throws IOException {
        final Path tmp = tmpDir.resolve(UUID.randomUUID().toString());
        int attempt = 0;
        while (true) {
            try {
                Files.createDirectories(tmpDir);
                Files.createFile(tmp);
                return tmp;
            } catch (final FileSystemException raced) {
                attempt += 1;
                if (attempt >= FileStorage.RESERVE_ATTEMPTS) {
                    throw raced;
                }
            }
        }
    }

    private static CompletableFuture<Void> move(final Path source, final Path dest) {
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    new ParentDirs(dest.getParent()).create();
                } catch (final IOException iex) {
                    throw new PanteraIOException(iex);
                }
                return dest;
            }
        ).thenAcceptAsync(
            dst -> {
                try {
                    FileStorage.atomicReplace(source, dst);
                } catch (final NoSuchFileException nfe) {
                    // Retry once: parent dir may have been removed by concurrent operation
                    try {
                        new ParentDirs(dst.getParent()).create();
                        FileStorage.atomicReplace(source, dst);
                    } catch (final IOException retry) {
                        retry.addSuppressed(nfe);
                        throw new PanteraIOException(retry);
                    }
                } catch (final IOException iex) {
                    throw new PanteraIOException(iex);
                }
            }
        );
    }

    /**
     * Rename a completed temp file onto its final key, replacing any existing
     * blob. The rename is ATOMIC, so a concurrent reader always observes
     * either the whole previous blob or the whole new one — never a
     * half-written or briefly-absent file. A plain {@code REPLACE_EXISTING}
     * lets the JDK degrade a same-key replace to copy-then-delete on some
     * filesystems, opening a window where {@code value()} sizes the file and
     * then fails at {@code FileChannel.open} with {@code NoSuchFileException};
     * requesting {@code ATOMIC_MOVE} closes that window (mirrors the S3
     * disk-cache write path). The temp file always shares the storage root
     * with its destination, so an atomic move is expected; a filesystem that
     * cannot honour it (some network mounts) falls back to a plain replace —
     * no worse than before this hardening.
     *
     * @param source Completed temp file
     * @param dst Final destination key path
     * @throws IOException On a move failure other than unsupported atomicity
     */
    private static void atomicReplace(final Path source, final Path dst) throws IOException {
        try {
            Files.move(
                source, dst,
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            );
        } catch (final FileSystemException recoverable) {
            // Fall back to a plain replace when the atomic move cannot apply:
            // the filesystem may not support ATOMIC_MOVE, or the destination is
            // a directory — which an atomic rename reports as a bare
            // FileSystemException ("Is a directory"), losing the
            // DirectoryNotEmptyException / NotDirectoryException that the upload
            // path-clash classifier turns into a 409. A plain replace restores
            // that classifiable exception and, where atomicity is merely
            // unsupported, is no worse than before this hardening; a missing
            // parent re-surfaces here as NoSuchFileException for the caller's
            // recreate-and-retry. The success path (a normal same-key replace,
            // where the reader race matters) still moves atomically.
            Files.move(source, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Converts key to path.
     * <p>
     * Validates the path is in storage directory and converts it to path.
     * Fails with {@link PanteraIOException} if key is out of storage location.
     * </p>
     *
     * @param key Key to validate.
     * @return Path future
     */
    private CompletableFuture<? extends Path> keyPath(final Key key) {
        final Path path = this.dir.resolve(key.string());
        final CompletableFuture<Path> res = new CompletableFuture<>();
        if (path.normalize().startsWith(path)) {
            res.complete(path);
        } else {
            res.completeExceptionally(
                new PanteraIOException(
                    String.format("Entry path is out of storage: %s", key)
                )
            );
        }
        return res;
    }

    /**
     * Converts key to path, with the same containment check as
     * {@link #keyPath(Key)}.
     *
     * @param key Key to validate.
     * @return Path inside the storage directory
     */
    private Path contained(final Key key) {
        final Path path = this.dir.resolve(key.string());
        if (!path.normalize().startsWith(path)) {
            throw new PanteraIOException(
                String.format("Entry path is out of storage: %s", key)
            );
        }
        return path;
    }
}
