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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * A module repository committed with git and archived by {@code git archive},
 * as codeload archives a ref: one top directory {@code <repo>-<commit>/}, a
 * global PAX header with the commit, and a PAX header for an entry whose path
 * or link target does not fit a ustar header. The host's {@code git} makes it
 * when there is one; otherwise an {@code alpine/git} container does. The
 * system property {@code terraform.it.git=container} forces the container.
 *
 * @since 2.2.21
 */
final class GitArchive {

    /**
     * Image of the git container.
     */
    static final String IMAGE = "alpine/git:2.49.1";

    /**
     * Environment of every git command: no user or system configuration, a
     * fixed author and committer.
     */
    private static final Map<String, String> ENV = Map.of(
        "GIT_CONFIG_GLOBAL", "/dev/null",
        "GIT_CONFIG_NOSYSTEM", "1",
        "GIT_AUTHOR_NAME", "Module Author",
        "GIT_AUTHOR_EMAIL", "author@example.com",
        "GIT_AUTHOR_DATE", "2026-01-02T03:04:05Z",
        "GIT_COMMITTER_NAME", "Module Author",
        "GIT_COMMITTER_EMAIL", "author@example.com",
        "GIT_COMMITTER_DATE", "2026-01-02T03:04:05Z"
    );

    /**
     * Files of the repository by path.
     */
    private final Map<String, byte[]> files = new LinkedHashMap<>();

    /**
     * Symbolic links of the repository: targets by path.
     */
    private final Map<String, String> links = new LinkedHashMap<>();

    /**
     * Add a file.
     *
     * @param path Path in the repository
     * @param text Content
     * @return This
     */
    GitArchive file(final String path, final String text) {
        this.files.put(path, text.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /**
     * Add a symbolic link.
     *
     * @param path Path in the repository
     * @param target Target, as the link holds it
     * @return This
     */
    GitArchive link(final String path, final String target) {
        this.links.put(path, target);
        return this;
    }

    /**
     * Commit the repository, tag the commit and archive the commit with
     * {@code git archive --format=tar.gz --prefix=<repo>-<commit>/}.
     *
     * @param dir Empty directory for the repository on the host
     * @param repo Repository name
     * @param tag Tag of the commit
     * @return The archive
     * @throws Exception When git fails
     */
    Archive archive(final Path dir, final String repo, final String tag) throws Exception {
        try (Workspace work = GitArchive.workspace(dir)) {
            for (final Map.Entry<String, byte[]> file : this.files.entrySet()) {
                work.write(file.getKey(), file.getValue());
            }
            for (final Map.Entry<String, String> link : this.links.entrySet()) {
                work.link(link.getKey(), link.getValue());
            }
            work.git("-c", "init.defaultBranch=main", "init", "-q");
            work.git("add", "-A");
            work.git("commit", "-q", "-m", "Module " + tag);
            work.git("tag", tag);
            final String commit = work.git("rev-parse", "HEAD").trim();
            work.git(
                "archive", "--format=tar.gz", String.format("--prefix=%s-%s/", repo, commit),
                "-o", work.output(), commit
            );
            return new Archive(commit, work.archive(), work.kind());
        }
    }

    /**
     * Keys of the PAX headers of a kind in a {@code .tar.gz}, read on the raw
     * blocks.
     *
     * @param tgz Archive
     * @param type Header type: {@code x} for an entry's, {@code g} global
     * @return Keys, in order, one per record
     * @throws IOException When the archive cannot be read
     */
    static List<String> paxKeys(final byte[] tgz, final char type) throws IOException {
        final byte[] tar;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(tgz))) {
            tar = in.readAllBytes();
        }
        final List<String> keys = new ArrayList<>(0);
        int pos = 0;
        while (pos + 512 <= tar.length && tar[pos] != 0) {
            final String octal = new String(tar, pos + 124, 12, StandardCharsets.US_ASCII)
                .replace("\0", "").trim();
            final int size = octal.isEmpty() ? 0 : Integer.parseInt(octal, 8);
            final char flag = (char) tar[pos + 156];
            pos += 512;
            if (flag == type) {
                final String data = new String(tar, pos, size, StandardCharsets.UTF_8);
                for (final String rec : data.split("\n")) {
                    final int space = rec.indexOf(' ');
                    final int equals = rec.indexOf('=');
                    if (space > 0 && equals > space) {
                        keys.add(rec.substring(space + 1, equals));
                    }
                }
            }
            pos += (size + 511) / 512 * 512;
        }
        return keys;
    }

    /**
     * Where git runs: the host's git when there is one, else a container.
     *
     * @param dir Empty directory on the host
     * @return Workspace
     * @throws IOException When the directory cannot be made
     */
    private static Workspace workspace(final Path dir) throws IOException {
        final Workspace res;
        if (!"container".equals(System.getProperty("terraform.it.git"))
            && GitArchive.hostGit()) {
            res = new Host(dir);
        } else {
            res = new Docker();
        }
        return res;
    }

    /**
     * Whether the host has a git.
     *
     * @return True when {@code git --version} succeeds
     */
    private static boolean hostGit() {
        boolean res;
        try {
            final Process proc = new ProcessBuilder("git", "--version")
                .redirectErrorStream(true).start();
            proc.getInputStream().readAllBytes();
            res = proc.waitFor(30L, TimeUnit.SECONDS) && proc.exitValue() == 0;
        } catch (final IOException err) {
            res = false;
        } catch (final InterruptedException err) {
            Thread.currentThread().interrupt();
            res = false;
        }
        return res;
    }

    /**
     * An archive {@code git archive} wrote.
     *
     * @param commit Commit archived
     * @param bytes The {@code .tar.gz}
     * @param git Which git wrote it: {@code host} or the container image
     * @since 2.2.21
     */
    record Archive(String commit, byte[] bytes, String git) {
    }

    /**
     * Where the repository is made and git runs.
     *
     * @since 2.2.21
     */
    private interface Workspace extends AutoCloseable {

        /**
         * Write a file of the repository.
         *
         * @param path Path in the repository
         * @param content Content
         * @throws IOException When it cannot be written
         */
        void write(String path, byte[] content) throws IOException;

        /**
         * Make a symbolic link in the repository.
         *
         * @param path Path in the repository
         * @param target Target
         * @throws Exception When it cannot be made
         */
        void link(String path, String target) throws Exception;

        /**
         * Run git in the repository.
         *
         * @param args Arguments
         * @return Its standard output
         * @throws Exception When it fails
         */
        String git(String... args) throws Exception;

        /**
         * Where {@code git archive} writes, as git sees it.
         *
         * @return Path
         */
        String output();

        /**
         * What {@code git archive} wrote.
         *
         * @return Bytes
         * @throws Exception When it cannot be read
         */
        byte[] archive() throws Exception;

        /**
         * Which git runs.
         *
         * @return {@code host} or the image
         */
        String kind();

        @Override
        void close();
    }

    /**
     * The host's git, in a directory of the host.
     *
     * @since 2.2.21
     */
    private static final class Host implements Workspace {

        /**
         * The repository.
         */
        private final Path repo;

        /**
         * The archive.
         */
        private final Path out;

        /**
         * Standard error of the last command.
         */
        private final Path err;

        /**
         * Ctor.
         *
         * @param dir Empty directory
         * @throws IOException When the repository directory cannot be made
         */
        Host(final Path dir) throws IOException {
            this.repo = Files.createDirectories(dir.resolve("repo"));
            this.out = dir.resolve("archive.tar.gz");
            this.err = dir.resolve("git.err");
        }

        @Override
        public void write(final String path, final byte[] content) throws IOException {
            final Path file = this.repo.resolve(path);
            Files.createDirectories(file.getParent());
            Files.write(file, content);
        }

        @Override
        public void link(final String path, final String target) throws IOException {
            final Path file = this.repo.resolve(path);
            Files.createDirectories(file.getParent());
            Files.createSymbolicLink(file, Path.of(target));
        }

        @Override
        public String git(final String... args) throws Exception {
            final List<String> cmd = new ArrayList<>(args.length + 1);
            cmd.add("git");
            cmd.addAll(List.of(args));
            final ProcessBuilder builder = new ProcessBuilder(cmd)
                .directory(this.repo.toFile())
                .redirectError(this.err.toFile());
            builder.environment().putAll(GitArchive.ENV);
            final Process proc = builder.start();
            final String stdout = new String(
                proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8
            );
            if (!proc.waitFor(60L, TimeUnit.SECONDS) || proc.exitValue() != 0) {
                throw new IllegalStateException(
                    String.format(
                        "%s failed: %s", cmd, Files.readString(this.err, StandardCharsets.UTF_8)
                    )
                );
            }
            return stdout;
        }

        @Override
        public String output() {
            return this.out.toString();
        }

        @Override
        public byte[] archive() throws IOException {
            return Files.readAllBytes(this.out);
        }

        @Override
        public String kind() {
            return "host";
        }

        @Override
        public void close() {
            // The directory is the test's.
        }
    }

    /**
     * Git in an {@code alpine/git} container.
     *
     * @since 2.2.21
     */
    private static final class Docker implements Workspace {

        /**
         * The repository in the container.
         */
        private static final String REPO = "/repo";

        /**
         * The container.
         */
        private final GenericContainer<?> box;

        /**
         * Ctor: starts the container.
         */
        @SuppressWarnings("resource")
        Docker() {
            this.box = new GenericContainer<>(DockerImageName.parse(GitArchive.IMAGE))
                .withCreateContainerCmdModifier(
                    cmd -> cmd.withEntrypoint("tail", "-f", "/dev/null")
                )
                .withEnv(GitArchive.ENV)
                .withWorkingDirectory(Docker.REPO);
            this.box.start();
        }

        @Override
        public void write(final String path, final byte[] content) {
            this.box.copyFileToContainer(Transferable.of(content), Docker.REPO + "/" + path);
        }

        @Override
        public void link(final String path, final String target) throws Exception {
            final String file = Docker.REPO + "/" + path;
            this.exec("mkdir", "-p", file.substring(0, file.lastIndexOf('/')));
            this.exec("ln", "-s", target, file);
        }

        @Override
        public String git(final String... args) throws Exception {
            final List<String> cmd = new ArrayList<>(args.length + 3);
            cmd.add("git");
            cmd.add("-C");
            cmd.add(Docker.REPO);
            cmd.addAll(List.of(args));
            return this.exec(cmd.toArray(new String[0]));
        }

        @Override
        public String output() {
            return "/tmp/archive.tar.gz";
        }

        @Override
        public byte[] archive() {
            return this.box.copyFileFromContainer(this.output(), InputStream::readAllBytes);
        }

        @Override
        public String kind() {
            return GitArchive.IMAGE;
        }

        @Override
        public void close() {
            this.box.stop();
        }

        /**
         * Run a command in the container.
         *
         * @param cmd Command
         * @return Its standard output
         * @throws Exception When it fails
         */
        private String exec(final String... cmd) throws Exception {
            final Container.ExecResult res = this.box.execInContainer(cmd);
            if (res.getExitCode() != 0) {
                throw new IllegalStateException(
                    String.format("%s failed: %s", List.of(cmd), res.getStderr())
                );
            }
            return res.getStdout();
        }
    }
}
