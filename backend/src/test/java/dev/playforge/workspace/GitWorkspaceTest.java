package dev.playforge.workspace;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitWorkspaceTest {

    @TempDir
    Path dir;

    @Test
    void revertPathPutsOneFileBackToHeadOrDeletesIt() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("new.md"), "made before any commit");
            assertThat(ws.revertPath("new.md")).isTrue();
            assertThat(dir.resolve("new.md")).doesNotExist();

            Files.writeString(dir.resolve("GAME.md"), "第 1 版");
            Files.writeString(dir.resolve("a.js"), "v1");
            ws.commitAll("v1");
            assertThat(ws.revertPath("GAME.md")).isFalse(); // unchanged

            Files.writeString(dir.resolve("GAME.md"), "edited");
            Files.writeString(dir.resolve("a.js"), "v2");
            assertThat(ws.revertPath("GAME.md")).isTrue();
            assertThat(Files.readString(dir.resolve("GAME.md"))).isEqualTo("第 1 版");
            assertThat(Files.readString(dir.resolve("a.js"))).isEqualTo("v2"); // only that file

            Files.delete(dir.resolve("GAME.md"));
            assertThat(ws.revertPath("GAME.md")).isTrue();
            assertThat(Files.readString(dir.resolve("GAME.md"))).isEqualTo("第 1 版");
            assertThat(ws.revertPath("missing.md")).isFalse();
        }
    }

    @Test
    void initAndCommit() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            assertThat(ws.head()).isEmpty();
            Files.writeString(dir.resolve("a.txt"), "hello");
            String hash = ws.commitAll("first");
            assertThat(hash).matches("[0-9a-f]{40}");
            assertThat(ws.head()).contains(hash);
        }
    }

    @Test
    void openExistingCreatesNothingAndChecksCommits() throws Exception {
        Path missing = dir.resolve("missing");
        assertThat(GitWorkspace.openExisting(missing)).isEmpty();
        assertThat(missing).doesNotExist();
        Files.createDirectories(missing);
        assertThat(GitWorkspace.openExisting(missing)).isEmpty(); // a directory without a repo
        assertThat(missing.resolve(".git")).doesNotExist();

        String hash;
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            hash = ws.commitAll("first");
        }
        try (GitWorkspace ws = GitWorkspace.openExisting(dir).orElseThrow()) {
            assertThat(ws.hasCommit(hash)).isTrue();
            assertThat(ws.hasCommit("0123456789abcdef0123456789abcdef01234567")).isFalse();
            assertThat(ws.hasCommit("no-such-ref")).isFalse();
            assertThat(ws.hasCommit(null)).isFalse();
        }
    }

    @Test
    void diffIncludesUntracked() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            String head = ws.commitAll("first");
            Files.writeString(dir.resolve("b.txt"), "新文件");
            String diff = ws.diffWorkingTree(head);
            assertThat(diff).contains("b.txt").contains("新文件").doesNotContain("a.txt");
        }
    }

    @Test
    void diffAgainstEmptyTreeWhenNoBase() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            assertThat(ws.diffWorkingTree(null)).contains("a.txt").contains("+hello");
        }
    }

    @Test
    void diffExcludesLockfilesAndBinaries() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("package-lock.json"), "{\"lockfileVersion\":3}");
            Files.writeString(dir.resolve("yarn.lock"), "# yarn");
            Files.write(dir.resolve("logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 13, 1, 2, 0});
            Files.writeString(dir.resolve("main.js"), "console.log('hi')");

            String diff = ws.diffWorkingTree(null);

            assertThat(diff).contains("main.js")
                    .doesNotContain("package-lock.json").doesNotContain("yarn.lock").doesNotContain("logo.png");
        }
    }

    @Test
    void diffCommitsMatchesTheWorkingTreeDiffItWasCommittedFrom() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            String first = ws.commitAll("first");
            Files.writeString(dir.resolve("a.txt"), "hello\nworld");
            Files.writeString(dir.resolve("package-lock.json"), "{}");
            Files.write(dir.resolve("logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 13, 1, 2, 0});
            Files.writeString(dir.resolve("b.js"), "let b = 1;");
            String expected = ws.diffWorkingTree(first);
            String second = ws.commitAll("second");
            Files.writeString(dir.resolve("a.txt"), "later edits are not part of it");
            String third = ws.commitAll("third");

            assertThat(ws.diffCommits(first, second)).isEqualTo(expected)
                    .contains("+world").contains("b.js").doesNotContain("package-lock.json").doesNotContain("logo.png");
            assertThat(ws.diffCommits(null, first)).contains("a.txt").contains("+hello");
            assertThat(ws.diffCommits(second, third)).contains("later edits");
            assertThat(ws.head()).contains(third); // reading history moves nothing
        }
    }

    @Test
    void checkoutTreeToWritesACommitsFilesElsewhere() throws Exception {
        Path out = dir.resolveSibling(dir.getFileName() + "-out");
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.createDirectories(dir.resolve("src"));
            Files.writeString(dir.resolve("src/main.js"), "v1");
            String first = ws.commitAll("first");
            Files.writeString(dir.resolve("src/main.js"), "v2");
            Files.writeString(dir.resolve("extra.js"), "added later");
            ws.commitAll("second");

            ws.checkoutTreeTo(first, out);

            assertThat(Files.readString(out.resolve("src/main.js"))).isEqualTo("v1");
            assertThat(out.resolve("extra.js")).doesNotExist();
            assertThat(Files.readString(dir.resolve("src/main.js"))).isEqualTo("v2");
        }
    }

    @Test
    void commitWithoutChangesReturnsHead() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            String first = ws.commitAll("first");
            assertThat(ws.commitAll("second")).isEqualTo(first);
        }
    }

    @Test
    void discardUncommittedChangesRestoresHeadAndRemovesUntracked() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve(".gitignore"), "node_modules/\n");
            Files.writeString(dir.resolve("a.txt"), "hello");
            String head = ws.commitAll("first");
            Files.writeString(dir.resolve("a.txt"), "changed");
            Files.createDirectories(dir.resolve("src"));
            Files.writeString(dir.resolve("src/leftover.js"), "x");
            Files.createDirectories(dir.resolve("node_modules"));
            Files.writeString(dir.resolve("node_modules/dep.js"), "keep me");

            ws.discardUncommittedChanges();

            assertThat(Files.readString(dir.resolve("a.txt"))).isEqualTo("hello");
            assertThat(dir.resolve("src/leftover.js")).doesNotExist();
            assertThat(dir.resolve("node_modules/dep.js")).exists();
            assertThat(ws.diffWorkingTree(head)).isEmpty();
        }
    }

    @Test
    void hasUncommittedChangesSeesEditsAndUntrackedButNotIgnored() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            assertThat(ws.hasUncommittedChanges()).isFalse();
            Files.writeString(dir.resolve("a.txt"), "hello");
            assertThat(ws.hasUncommittedChanges()).isTrue(); // no commit yet: any file counts
            Files.writeString(dir.resolve(".gitignore"), "node_modules/\n");
            ws.commitAll("first");
            assertThat(ws.hasUncommittedChanges()).isFalse();
            Files.createDirectories(dir.resolve("node_modules"));
            Files.writeString(dir.resolve("node_modules/dep.js"), "x");
            assertThat(ws.hasUncommittedChanges()).isFalse();
            Files.writeString(dir.resolve("a.txt"), "changed");
            assertThat(ws.hasUncommittedChanges()).isTrue();
            ws.commitAll("second");
            Files.writeString(dir.resolve("new.js"), "x");
            assertThat(ws.hasUncommittedChanges()).isTrue();
        }
    }

    @Test
    void discardWithoutHeadRemovesUntracked() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("leftover.js"), "x");
            ws.discardUncommittedChanges();
            assertThat(dir.resolve("leftover.js")).doesNotExist();
        }
    }

    @Test
    void commitIgnoresRepositoryHooks() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Path hook = dir.resolve(".git/hooks/pre-commit");
            Files.createDirectories(hook.getParent());
            Files.writeString(hook, "#!/bin/sh\nexit 1\n");
            hook.toFile().setExecutable(true);
            Files.writeString(dir.resolve("a.txt"), "hello");
            assertThat(ws.commitAll("first")).matches("[0-9a-f]{40}");
        }
    }

    @Test
    void commitStagesDeletions() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "hello");
            String first = ws.commitAll("first");
            Files.delete(dir.resolve("a.txt"));
            String second = ws.commitAll("delete");
            assertThat(second).isNotEqualTo(first);
            assertThat(ws.diffWorkingTree(second)).isEmpty();
        }
    }

    @Test
    void restoreTreeMakesANewCommitWithTheOldVersionsFiles() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "v1");
            String v1 = ws.commitAll("v1");
            Files.writeString(dir.resolve("a.txt"), "v2");
            Files.writeString(dir.resolve("b.txt"), "added later");
            String v2 = ws.commitAll("v2");

            String restored = ws.restoreTree(v1, "restore: 回到第 1 版");

            assertThat(restored).matches("[0-9a-f]{40}").isNotEqualTo(v1).isNotEqualTo(v2);
            assertThat(ws.head()).contains(restored);
            assertThat(Files.readString(dir.resolve("a.txt"))).isEqualTo("v1");
            assertThat(dir.resolve("b.txt")).doesNotExist();
            assertThat(ws.diffWorkingTree(v1)).isEmpty();
            assertThat(ws.diffWorkingTree(restored)).isEmpty();
            try (Git git = Git.open(dir.toFile())) {
                List<RevCommit> log = new ArrayList<>();
                git.log().call().forEach(log::add);
                assertThat(log).extracting(RevCommit::getName).containsExactly(restored, v2, v1);
                assertThat(log.get(0).getParent(0).getName()).isEqualTo(v2);
                assertThat(log.get(0).getFullMessage()).isEqualTo("restore: 回到第 1 版");
            }
        }
    }

    @Test
    void restoreTreeOfTheCurrentTreeStillCommits() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "v1");
            String v1 = ws.commitAll("v1");
            String restored = ws.restoreTree(v1, "restore");
            assertThat(restored).isNotEqualTo(v1);
            assertThat(ws.head()).contains(restored);
        }
    }

    @Test
    void restoreTreeThatFailsBetweenTheResetsPutsTheRepoBack() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "v1");
            String v1 = ws.commitAll("v1");
            Files.writeString(dir.resolve("a.txt"), "v2");
            Files.writeString(dir.resolve("b.txt"), "added later");
            String v2 = ws.commitAll("v2");

            assertThatThrownBy(() -> ws.restoreTree(v1, "restore", () -> {
                throw new IllegalStateException("boom between the resets");
            })).hasMessageContaining("boom between the resets");

            assertThat(ws.head()).contains(v2);
            assertThat(Files.readString(dir.resolve("a.txt"))).isEqualTo("v2");
            assertThat(Files.readString(dir.resolve("b.txt"))).isEqualTo("added later");
            assertThat(ws.diffWorkingTree(v2)).isEmpty();
        }
    }

    @Test
    void resetHardMovesHeadAndWorkingTreeBack() throws Exception {
        try (GitWorkspace ws = GitWorkspace.openOrInit(dir)) {
            Files.writeString(dir.resolve("a.txt"), "v1");
            String v1 = ws.commitAll("v1");
            Files.writeString(dir.resolve("a.txt"), "v2");
            Files.writeString(dir.resolve("b.txt"), "added later");
            ws.commitAll("v2");

            ws.resetHard(v1);

            assertThat(ws.head()).contains(v1);
            assertThat(Files.readString(dir.resolve("a.txt"))).isEqualTo("v1");
            assertThat(dir.resolve("b.txt")).doesNotExist();
        }
    }
}
