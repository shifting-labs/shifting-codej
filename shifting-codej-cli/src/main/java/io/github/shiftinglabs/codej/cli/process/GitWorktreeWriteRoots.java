/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.shiftinglabs.codej.cli.process;

import com.google.common.collect.ImmutableList;
import io.github.shiftinglabs.codej.cli.driver.AgentUnavailableException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkState;
import static io.github.shiftinglabs.codej.cli.driver.Checks.isSha;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.util.Objects.requireNonNull;

/**
 * Writable Git metadata for one linked task worktree, excluding sibling branches and shared configuration. On Linux the branch's
 * folder is granted instead of its file, so the host gives each task's branch a folder of its own.
 */
public final class GitWorktreeWriteRoots
{
    private static final int MAXIMUM_METADATA_BYTES = 4096;

    /**
     * Files in the worktree's Git directory that ordinary work never writes but every Git command reads to find the repository
     * and its settings. Planted, they would steer the SDK's own unsandboxed Git to another configuration.
     */
    public static final List<String> PROTECTED_METADATA = ImmutableList.of("commondir", "gitdir", "config.worktree");

    private GitWorktreeWriteRoots() {}

    public static List<String> writableRoots(Path worktree)
    {
        return writableRoots(worktree, System.getProperty("os.name").equals("Linux"));
    }

    static List<String> writableRoots(Path worktree, boolean linux)
    {
        requireNonNull(worktree, "worktree is null");
        try {
            Linked linked = linked(worktree);
            Path cwd = linked.cwd();
            Path gitDirectory = linked.gitDirectory();
            Path commonDirectory = linked.commonDirectory();
            Path objects = linked.objects();
            String head = linked.head();
            if (!head.startsWith("ref: refs/heads/")) {
                requireRebase(gitDirectory, head);
                return ImmutableList.of(cwd.toString(), gitDirectory.toString(), objects.toString());
            }
            String ref = head.substring("ref: ".length());
            checkState(validRef(ref), "Agent branch ref is unsafe");
            Path branch = commonDirectory.resolve(ref);
            Path reflog = commonDirectory.resolve("logs").resolve(ref);
            ImmutableList<Path> files = ImmutableList.of(branch, Path.of(branch + ".lock"), reflog, Path.of(reflog + ".lock"));
            for (Path file : files) {
                requireUnlinkedPath(file);
                checkState(!Files.exists(file, NOFOLLOW_LINKS) || Files.isRegularFile(file, NOFOLLOW_LINKS), "Agent branch metadata is not a regular file: %s", file);
            }
            if (linux) {
                // Linux's sandboxes grant folders, not single files, and Git replaces a ref by renaming its lock file over it. So the
                // branch needs a folder of its own, which is granted whole.
                if (ref.split("/").length <= 3) {
                    throw new AgentUnavailableException("On Linux an agent branch needs a folder of its own, not a place directly in refs/heads: " + ref);
                }
                return ImmutableList.of(cwd.toString(), gitDirectory.toString(), objects.toString(), ownFolder(branch).toString(), ownFolder(reflog).toString());
            }
            return ImmutableList.<Path>builder().add(cwd, gitDirectory, objects).addAll(files).build().stream()
                    .map(Path::toString).collect(ImmutableList.toImmutableList());
        }
        catch (IOException failure) {
            throw new AgentUnavailableException("Agent Git metadata cannot be verified", failure);
        }
    }

    /**
     * Everything in the worktree's shared Git directory that is not this worktree's: other branches, tags and remote refs, packed
     * refs, the main checkout's HEAD and index, and the rest. Claude Code opens a linked worktree's whole shared directory to its
     * sandboxed commands, and its deny rules outrank its allow rules, so each of these is denied by name. Kept: the objects, this
     * worktree's own Git directory, and, when it commits, its branch and that branch's log, as {@link #writableRoots} grants them.
     * Only what exists now is listed; a later entry, such as a branch another task makes, is not.
     */
    public static List<String> sharedDeniedWrites(Path worktree, boolean commits)
    {
        return sharedDeniedWrites(worktree, commits, System.getProperty("os.name").equals("Linux"));
    }

    static List<String> sharedDeniedWrites(Path worktree, boolean commits, boolean linux)
    {
        requireNonNull(worktree, "worktree is null");
        try {
            Linked linked = linked(worktree);
            ImmutableList.Builder<Path> kept = ImmutableList.<Path>builder().add(linked.objects(), linked.gitDirectory());
            if (commits) {
                String ref = ownBranch(linked);
                for (Path path : ImmutableList.of(linked.commonDirectory().resolve(ref), linked.commonDirectory().resolve("logs").resolve(ref))) {
                    if (linux) {
                        kept.add(path.getParent());
                    }
                    else {
                        kept.add(path, Path.of(path + ".lock"));
                    }
                }
            }
            ImmutableList.Builder<String> denied = ImmutableList.builder();
            deny(linked.commonDirectory(), kept.build(), denied);
            return denied.build();
        }
        catch (IOException failure) {
            throw new AgentUnavailableException("Agent Git metadata cannot be verified", failure);
        }
    }

    /** The branch this worktree writes: the one checked out, or the one a rebase in progress will move. */
    private static String ownBranch(Linked linked)
            throws IOException
    {
        if (linked.head().startsWith("ref: refs/heads/")) {
            String ref = linked.head().substring("ref: ".length());
            checkState(validRef(ref), "Agent branch ref is unsafe");
            return ref;
        }
        requireRebase(linked.gitDirectory(), linked.head());
        Path merge = linked.gitDirectory().resolve("rebase-merge");
        return metadata((Files.exists(merge, NOFOLLOW_LINKS) ? merge : linked.gitDirectory().resolve("rebase-apply")).resolve("head-name"));
    }

    /** Denies each entry under {@code directory} that neither is a kept path nor leads to one. */
    private static void deny(Path directory, List<Path> kept, ImmutableList.Builder<String> denied)
            throws IOException
    {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (kept.contains(entry)) {
                    continue;
                }
                List<Path> below = kept.stream().filter(path -> path.startsWith(entry)).toList();
                if (!below.isEmpty() && Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    deny(entry, below, denied);
                }
                else {
                    denied.add(entry.toString());
                }
            }
        }
    }

    private static Linked linked(Path worktree)
            throws IOException
    {
        Path cwd = worktree.toRealPath();
        checkState(Files.isDirectory(cwd), "Agent worktree is not a directory");
        Path gitFile = cwd.resolve(".git");
        String pointer = metadata(gitFile);
        checkState(pointer.startsWith("gitdir: "), "Agent Git writes require a linked worktree .git file");
        Path gitDirectory = canonicalDirectory(cwd.resolve(pointer.substring("gitdir: ".length())));
        Path commonDirectory = canonicalDirectory(gitDirectory.resolve(metadata(gitDirectory.resolve("commondir"))));
        checkState(gitDirectory.getParent().equals(commonDirectory.resolve("worktrees")), "Agent Git directory is outside the common worktrees directory");
        Path backPointer = gitDirectory.resolve(metadata(gitDirectory.resolve("gitdir")));
        requireUnlinkedPath(backPointer);
        checkState(backPointer.toRealPath().equals(gitFile), "Agent Git back-pointer does not match the worktree");
        return new Linked(cwd, gitDirectory, commonDirectory, canonicalDirectory(commonDirectory.resolve("objects")), metadata(gitDirectory.resolve("HEAD")));
    }

    private record Linked(Path cwd, Path gitDirectory, Path commonDirectory, Path objects, String head) {}

    /** The ref's folder, made when missing since a sandbox grants only what exists, and holding no other ref. */
    private static Path ownFolder(Path ref)
            throws IOException
    {
        Path folder = Files.createDirectories(ref.getParent());
        String name = ref.getFileName().toString();
        List<String> others;
        try (Stream<Path> entries = Files.list(folder)) {
            // A ref's name never starts with a dot, so a sandbox's own markers there are not refs.
            others = entries.map(entry -> entry.getFileName().toString())
                    .filter(entry -> !entry.startsWith(".") && !entry.equals(name) && !entry.equals(name + ".lock"))
                    .sorted()
                    .toList();
        }
        if (!others.isEmpty()) {
            throw new AgentUnavailableException("On Linux an agent branch needs a folder of its own; " + folder + " also holds " + others);
        }
        return folder;
    }

    private static void requireRebase(Path gitDirectory, String head)
            throws IOException
    {
        checkState(isSha(head), "Agent Git writes require a named local branch or an in-progress rebase");
        Path merge = gitDirectory.resolve("rebase-merge");
        Path apply = gitDirectory.resolve("rebase-apply");
        checkState(Files.exists(merge, NOFOLLOW_LINKS) != Files.exists(apply, NOFOLLOW_LINKS), "Agent Git writes require exactly one rebase state directory");
        Path rebase = canonicalDirectory(Files.exists(merge, NOFOLLOW_LINKS) ? merge : apply);
        String ref = metadata(rebase.resolve("head-name"));
        checkState(ref.startsWith("refs/heads/") && validRef(ref), "Agent rebase branch ref is unsafe");
        checkState(isSha(metadata(rebase.resolve("orig-head"))) && isSha(metadata(rebase.resolve("onto"))), "Agent rebase commit metadata is unsafe");
    }

    private static String metadata(Path path)
            throws IOException
    {
        checkState(Files.isRegularFile(path, NOFOLLOW_LINKS), "Agent Git metadata is not a regular file: %s", path);
        requireUnlinkedPath(path);
        byte[] bytes;
        try (InputStream input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAXIMUM_METADATA_BYTES + 1);
        }
        checkState(bytes.length <= MAXIMUM_METADATA_BYTES, "Agent Git metadata is too large: %s", path);
        String value = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().strip();
        checkState(!value.isEmpty() && !value.contains("\n") && !value.contains("\r"), "Agent Git metadata must contain one nonempty line: %s", path);
        return value;
    }

    private static Path canonicalDirectory(Path path)
            throws IOException
    {
        requireUnlinkedPath(path.toAbsolutePath());
        Path normalized = path.toAbsolutePath().normalize();
        requireUnlinkedPath(normalized);
        checkState(Files.isDirectory(normalized, NOFOLLOW_LINKS), "Agent Git path is not a directory: %s", normalized);
        return normalized.toRealPath();
    }

    private static void requireUnlinkedPath(Path path)
    {
        for (Path current = path; current != null; current = current.getParent()) {
            checkState(!Files.isSymbolicLink(current), "Agent Git path contains a symbolic link: %s", current);
        }
    }

    private static boolean validRef(String ref)
    {
        if (ref.endsWith("/") || ref.endsWith(".") || ref.contains("..") || ref.contains("//") || ref.contains("@{")) {
            return false;
        }
        for (String component : ref.split("/")) {
            if (component.startsWith(".") || component.endsWith(".lock")) {
                return false;
            }
        }
        return ref.chars().noneMatch(value -> value <= ' ' || value == 127 || "~^:?*[\\".indexOf(value) >= 0);
    }
}
