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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestGitWorktreeWriteRoots
{
    @TempDir
    private Path temporary;

    private Path worktree;
    private Path common;
    private Path gitDirectory;

    @BeforeEach
    void setUp()
            throws IOException
    {
        temporary = temporary.toRealPath();
        worktree = Files.createDirectory(temporary.resolve("worktree"));
        common = Files.createDirectories(temporary.resolve("repository/.git"));
        gitDirectory = Files.createDirectories(common.resolve("worktrees/task"));
        Files.createDirectory(common.resolve("objects"));
        Files.writeString(worktree.resolve(".git"), "gitdir: " + gitDirectory + "\n");
        Files.writeString(gitDirectory.resolve("gitdir"), worktree.resolve(".git") + "\n");
        Files.writeString(gitDirectory.resolve("commondir"), "../..\n");
        Files.writeString(gitDirectory.resolve("HEAD"), "ref: refs/heads/codej/task\n");
    }

    @Test
    void grantsOnlyLinkedMetadataAndExactBranchFiles()
    {
        assertThat(GitWorktreeWriteRoots.writableRoots(worktree, false)).containsExactly(
                worktree.toString(),
                gitDirectory.toString(),
                common.resolve("objects").toString(),
                common.resolve("refs/heads/codej/task").toString(),
                common.resolve("refs/heads/codej/task.lock").toString(),
                common.resolve("logs/refs/heads/codej/task").toString(),
                common.resolve("logs/refs/heads/codej/task.lock").toString());
    }

    @Test
    void linuxGrantsTheFoldersOfABranchThatHasThemAlone()
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), "ref: refs/heads/codej/task-1/name\n");
        Files.createDirectories(common.resolve("refs/heads/codej/task-1"));
        Files.writeString(common.resolve("refs/heads/codej/task-1/name"), "a".repeat(40) + "\n");
        // A sandbox's marker is not a ref.
        Files.createDirectory(common.resolve("refs/heads/codej/task-1/.git"));

        assertThat(GitWorktreeWriteRoots.writableRoots(worktree, true)).containsExactly(
                worktree.toString(),
                gitDirectory.toString(),
                common.resolve("objects").toString(),
                common.resolve("refs/heads/codej/task-1").toString(),
                common.resolve("logs/refs/heads/codej/task-1").toString());
        assertThat(common.resolve("logs/refs/heads/codej/task-1")).isDirectory();
    }

    @Test
    void linuxRefusesAFolderAnotherBranchShares()
            throws IOException
    {
        Files.createDirectories(common.resolve("refs/heads/codej"));
        Files.writeString(common.resolve("refs/heads/codej/another"), "a".repeat(40) + "\n");

        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree, true))
                .hasMessageContaining("folder of its own")
                .hasMessageContaining("another");
    }

    @Test
    void linuxRefusesABranchDirectlyInHeads()
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), "ref: refs/heads/task\n");

        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree, true)).hasMessageContaining("folder of its own");
    }

    @Test
    void deniesEverySharedEntryButTheTaskOwn()
            throws IOException
    {
        shared();

        List<String> denied = GitWorktreeWriteRoots.sharedDeniedWrites(worktree, true, false);

        assertThat(denied).containsExactlyInAnyOrder(Stream.of("HEAD", "index", "packed-refs", "config", "hooks", "worktrees/other", "refs/tags",
                "refs/heads/main", "refs/heads/codej/other", "logs/HEAD", "logs/refs/heads/main").map(path -> common.resolve(path).toString()).toArray(String[]::new));
    }

    @Test
    void deniesTheTaskBranchToo()
            throws IOException
    {
        shared();

        assertThat(GitWorktreeWriteRoots.sharedDeniedWrites(worktree, false, false))
                .contains(common.resolve("refs").toString(), common.resolve("logs").toString())
                .doesNotContain(common.resolve("objects").toString(), gitDirectory.toString());
    }

    @Test
    void linuxKeepsTheBranchFolderWhole()
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), "ref: refs/heads/codej/t1/name\n");
        Files.createDirectories(common.resolve("refs/heads/codej/t1"));
        Files.writeString(common.resolve("refs/heads/codej/t1/name"), "a".repeat(40) + "\n");
        Files.createDirectories(common.resolve("refs/heads/codej/t2"));
        Files.writeString(common.resolve("refs/heads/codej/t2/name"), "a".repeat(40) + "\n");

        assertThat(GitWorktreeWriteRoots.sharedDeniedWrites(worktree, true, true)).containsExactly(common.resolve("refs/heads/codej/t2").toString());
    }

    @Test
    void aRebaseKeepsTheBranchItWillMove()
            throws IOException
    {
        shared();
        createRebase("rebase-merge");

        assertThat(GitWorktreeWriteRoots.sharedDeniedWrites(worktree, true, false))
                .contains(common.resolve("refs/heads/codej/other").toString())
                .doesNotContain(common.resolve("refs/heads/codej/task").toString(), common.resolve("refs/heads/codej").toString());
    }

    /** A shared Git directory as another checkout and task leave it, beside this task's branch. */
    private void shared()
            throws IOException
    {
        for (String file : List.of("HEAD", "index", "packed-refs", "config", "refs/heads/main", "refs/heads/codej/task", "refs/heads/codej/task.lock",
                "refs/heads/codej/other", "refs/tags/v1", "logs/HEAD", "logs/refs/heads/main", "logs/refs/heads/codej/task", "worktrees/other/HEAD")) {
            Files.createDirectories(common.resolve(file).getParent());
            Files.writeString(common.resolve(file), "a".repeat(40) + "\n");
        }
        Files.createDirectories(common.resolve("hooks"));
    }

    @Test
    void branchChangeProducesDifferentSnapshot()
            throws IOException
    {
        var original = GitWorktreeWriteRoots.writableRoots(worktree, false);
        Files.writeString(gitDirectory.resolve("HEAD"), "ref: refs/heads/codej/another\n");
        assertThat(GitWorktreeWriteRoots.writableRoots(worktree, false)).isNotEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rebase-merge", "rebase-apply"})
    void grantsOnlyIndexAndObjectsForDetachedRebase(String directory)
            throws IOException
    {
        createRebase(directory);
        assertThat(GitWorktreeWriteRoots.writableRoots(worktree)).containsExactly(worktree.toString(), gitDirectory.toString(), common.resolve("objects").toString());
    }

    @Test
    void rejectsDetachedHeadWithoutRebase()
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), "a".repeat(40));
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("exactly one rebase state");
    }

    @Test
    void rejectsAmbiguousRebaseState()
            throws IOException
    {
        createRebase("rebase-merge");
        createRebase("rebase-apply");
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("exactly one rebase state");
    }

    @ParameterizedTest
    @ValueSource(strings = {"head-name", "orig-head", "onto"})
    void rejectsSymlinkedRebaseMetadata(String name)
            throws IOException
    {
        Path rebase = createRebase("rebase-merge");
        Path replacement = temporary.resolve(name);
        Files.move(rebase.resolve(name), replacement);
        Files.createSymbolicLink(rebase.resolve(name), replacement);
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("regular file");
    }

    @Test
    void rejectsSymlinkedRebaseDirectory()
            throws IOException
    {
        Path rebase = createRebase("rebase-merge");
        Path replacement = temporary.resolve("rebase");
        Files.move(rebase, replacement);
        Files.createSymbolicLink(rebase, replacement);
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("symbolic link");
    }

    @ParameterizedTest
    @ValueSource(strings = {"head-name", "orig-head", "onto"})
    void rejectsInvalidRebaseMetadata(String name)
            throws IOException
    {
        Path rebase = createRebase("rebase-merge");
        Files.writeString(rebase.resolve(name), "refs/heads/../main");
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("unsafe");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "a1234567", "ref: refs/tags/test", "ref: refs/heads/", "ref: refs/heads/../main",
            "ref: refs/heads/main.lock", "ref: refs/heads/a b", "ref: refs/heads/a\nb"})
    void rejectsDetachedOrUnsafeHead(String head)
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), head);
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gitdir", "commondir", "HEAD"})
    void rejectsSymlinkedMetadata(String name)
            throws IOException
    {
        Path metadata = gitDirectory.resolve(name);
        Path replacement = temporary.resolve(name);
        Files.move(metadata, replacement);
        Files.createSymbolicLink(metadata, replacement);
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("regular file");
    }

    @Test
    void rejectsSymlinkedGitFile()
            throws IOException
    {
        Path replacement = temporary.resolve("pointer");
        Files.move(worktree.resolve(".git"), replacement);
        Files.createSymbolicLink(worktree.resolve(".git"), replacement);
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("regular file");
    }

    @Test
    void rejectsSymlinkInGitDirectoryPointer()
            throws IOException
    {
        Path alias = Files.createSymbolicLink(temporary.resolve("alias"), gitDirectory);
        Files.writeString(worktree.resolve(".git"), "gitdir: " + alias + "\n");
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("symbolic link");
    }

    @ParameterizedTest
    @ValueSource(strings = {"objects", "refs", "logs"})
    void rejectsSymlinkedWritableRootAncestors(String name)
            throws IOException
    {
        Path path = common.resolve(name);
        Files.deleteIfExists(path);
        Files.createSymbolicLink(path, Files.createDirectory(temporary.resolve("outside")));
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("symbolic link");
    }

    @Test
    void rejectsSymlinkedBranchFile()
            throws IOException
    {
        Path branch = common.resolve("refs/heads/codej/task");
        Files.createDirectories(branch.getParent());
        Files.createSymbolicLink(branch, Files.writeString(temporary.resolve("main"), "protected"));
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("symbolic link");
    }

    @Test
    void rejectsMismatchedBackPointer()
            throws IOException
    {
        Path other = Files.writeString(temporary.resolve("other"), "other");
        Files.writeString(gitDirectory.resolve("gitdir"), other.toString());
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("back-pointer");
    }

    @Test
    void rejectsUnrelatedCommonDirectory()
            throws IOException
    {
        Path other = Files.createDirectory(temporary.resolve("other"));
        Files.writeString(gitDirectory.resolve("commondir"), other.toString());
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("outside the common worktrees directory");
    }

    @Test
    void rejectsOversizedMetadata()
            throws IOException
    {
        Files.writeString(worktree.resolve(".git"), "x".repeat(4097));
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("too large");
    }

    @Test
    void rejectsDirectoryAtBranchFile()
            throws IOException
    {
        Files.createDirectories(common.resolve("refs/heads/codej/task"));
        assertThatThrownBy(() -> GitWorktreeWriteRoots.writableRoots(worktree)).hasMessageContaining("branch metadata is not a regular file");
    }

    private Path createRebase(String name)
            throws IOException
    {
        Files.writeString(gitDirectory.resolve("HEAD"), "a".repeat(40));
        Path rebase = Files.createDirectory(gitDirectory.resolve(name));
        Files.writeString(rebase.resolve("head-name"), "refs/heads/codej/task\n");
        Files.writeString(rebase.resolve("orig-head"), "b".repeat(40));
        Files.writeString(rebase.resolve("onto"), "a".repeat(40));
        return rebase;
    }
}
