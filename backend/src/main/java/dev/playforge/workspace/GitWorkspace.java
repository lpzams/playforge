package dev.playforge.workspace;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.NotIgnoredFilter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** A project's git repository on the host. One repo per game project. */
public final class GitWorkspace implements AutoCloseable {

    private static final Set<String> LOCKFILES = Set.of("package-lock.json", "pnpm-lock.yaml", "yarn.lock");
    private static final PersonIdent IDENT = new PersonIdent("PlayForge", "playforge@localhost");

    private final Git git;

    private GitWorkspace(Git git) {
        this.git = git;
    }

    public static GitWorkspace openOrInit(Path dir) {
        try {
            Files.createDirectories(dir);
            if (Files.isDirectory(dir.resolve(".git"))) return new GitWorkspace(Git.open(dir.toFile()));
            return new GitWorkspace(Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (GitAPIException e) {
            throw new IllegalStateException("git init failed in " + dir, e);
        }
    }

    /** The repository in {@code dir}, or empty when there is none. Unlike {@link #openOrInit} it creates nothing. */
    public static Optional<GitWorkspace> openExisting(Path dir) {
        if (!Files.isDirectory(dir.resolve(".git"))) return Optional.empty();
        try {
            return Optional.of(new GitWorkspace(Git.open(dir.toFile())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whether {@code commit} resolves to a commit object that is actually in this repository. */
    public boolean hasCommit(String commit) {
        if (commit == null) return false;
        Repository repo = git.getRepository();
        try (RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(commit);
            if (id == null) return false;
            walk.parseCommit(id);
            return true;
        } catch (IOException | org.eclipse.jgit.errors.RevisionSyntaxException e) {
            return false; // missing object, not a commit, or not a revision at all
        }
    }

    public Optional<String> head() {
        try {
            ObjectId id = git.getRepository().resolve("HEAD");
            return Optional.ofNullable(id).map(ObjectId::getName);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Puts one file back to its HEAD version, or deletes it when HEAD doesn't have it (or there is no commit yet).
     * Returns whether the working tree file changed.
     */
    public boolean revertPath(String path) {
        Repository repo = git.getRepository();
        Path file = repo.getWorkTree().toPath().resolve(path);
        try {
            byte[] committed = null;
            ObjectId tree = repo.resolve("HEAD^{tree}");
            if (tree != null) {
                try (TreeWalk walk = TreeWalk.forPath(repo, path, tree)) {
                    if (walk != null) committed = repo.open(walk.getObjectId(0)).getBytes();
                }
            }
            byte[] current = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            if (java.util.Arrays.equals(committed, current)) return false;
            if (committed == null) Files.deleteIfExists(file);
            else Files.write(file, committed);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Unified diff from {@code baseCommit} (null = empty tree) to the working tree, including untracked files. */
    public String diffWorkingTree(String baseCommit) {
        Repository repo = git.getRepository();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DiffFormatter fmt = new DiffFormatter(out)) {
            fmt.setRepository(repo);
            fmt.setPathFilter(new NotIgnoredFilter(1));
            List<DiffEntry> entries = fmt.scan(baseTree(repo, baseCommit), new FileTreeIterator(repo)).stream()
                    .filter(e -> !excludedFromDiff(repo, e))
                    .toList();
            fmt.format(entries);
            fmt.flush();
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Unified diff from {@code baseCommit} (null = empty tree) to {@code commit}, with the same exclusions as
     * {@link #diffWorkingTree}: what that diff was when {@code commit} was made from the working tree. Reads only
     * history, so the working tree and HEAD are left alone.
     */
    public String diffCommits(String baseCommit, String commit) {
        Repository repo = git.getRepository();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DiffFormatter fmt = new DiffFormatter(out)) {
            fmt.setRepository(repo);
            List<DiffEntry> entries = fmt.scan(baseTree(repo, baseCommit), baseTree(repo, commit)).stream()
                    .filter(e -> !excludedFromCommitDiff(repo, e))
                    .toList();
            fmt.format(entries);
            fmt.flush();
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes every regular file of {@code commit}'s tree under {@code target} (created if needed). */
    public void checkoutTreeTo(String commit, Path target) throws IOException {
        Path root = target.toAbsolutePath().normalize();
        Files.createDirectories(root);
        forEachFile(commit, (path, content) -> {
            Path file = root.resolve(path).normalize();
            if (!file.startsWith(root)) throw new IOException("path escapes the target: " + path);
            Files.createDirectories(file.getParent());
            Files.copy(content, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        });
    }

    /** Lockfiles and binary files add noise (and tokens) to reviews without being reviewable. */
    private static boolean excludedFromDiff(Repository repo, DiffEntry e) {
        String path = e.getChangeType() == DiffEntry.ChangeType.DELETE ? e.getOldPath() : e.getNewPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (LOCKFILES.contains(name)) return true;
        if (e.getChangeType() == DiffEntry.ChangeType.DELETE) return false;
        Path file = repo.getWorkTree().toPath().resolve(path);
        try (InputStream in = Files.newInputStream(file)) {
            return RawText.isBinary(in.readNBytes(8000));
        } catch (IOException ex) {
            return false;
        }
    }

    /** {@link #excludedFromDiff} for a diff between commits: the new content is read from the object store. */
    private static boolean excludedFromCommitDiff(Repository repo, DiffEntry e) {
        String path = e.getChangeType() == DiffEntry.ChangeType.DELETE ? e.getOldPath() : e.getNewPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (LOCKFILES.contains(name)) return true;
        if (e.getChangeType() == DiffEntry.ChangeType.DELETE) return false;
        try (InputStream in = repo.open(e.getNewId().toObjectId()).openStream()) {
            return RawText.isBinary(in.readNBytes(8000));
        } catch (IOException ex) {
            return false;
        }
    }

    /** Stages everything (incl. deletions) and commits. Returns the current head when nothing changed. */
    public String commitAll(String message) {
        try {
            Optional<String> head = head();
            Status status = git.status().call();
            if (head.isPresent() && status.isClean()) return head.get();
            git.add().addFilepattern(".").call();
            git.add().addFilepattern(".").setUpdate(true).call();
            return git.commit().setMessage(message).setAuthor(IDENT).setCommitter(IDENT).setSign(false).setNoVerify(true)
                    .call().getName();
        } catch (GitAPIException e) {
            throw new IllegalStateException("git commit failed", e);
        }
    }

    /**
     * Makes a new commit on top of HEAD whose tree is {@code commit}'s: reset --hard to it (working tree and
     * index become that version, files added later are deleted), reset --soft back to the original HEAD, commit.
     * History stays linear and nothing is lost. Returns the new commit. If any step fails, HEAD, index and working
     * tree are reset back to the original HEAD before the exception is rethrown.
     */
    public String restoreTree(String commit, String message) {
        return restoreTree(commit, message, () -> { });
    }

    /** {@link #restoreTree(String, String)} with {@code betweenResets} run after the hard reset (a test seam). */
    public String restoreTree(String commit, String message, Runnable betweenResets) {
        String original = head().orElseThrow(() -> new IllegalStateException("nothing to restore onto: no commits yet"));
        try {
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(commit).call();
            betweenResets.run();
            git.reset().setMode(ResetCommand.ResetType.SOFT).setRef(original).call();
            return git.commit().setMessage(message).setAuthor(IDENT).setCommitter(IDENT).setSign(false).setNoVerify(true)
                    .setAllowEmpty(true).call().getName();
        } catch (GitAPIException e) {
            IllegalStateException failure = new IllegalStateException("git restore of " + commit + " failed", e);
            putBack(original, failure);
            throw failure;
        } catch (RuntimeException e) {
            putBack(original, e);
            throw e;
        }
    }

    private void putBack(String original, Exception failure) {
        try {
            resetHard(original);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** reset --hard: HEAD, index and working tree become {@code commit} (untracked files are left alone). */
    public void resetHard(String commit) {
        try {
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(commit).call();
        } catch (GitAPIException e) {
            throw new IllegalStateException("git reset --hard " + commit + " failed", e);
        }
    }

    /**
     * Restores tracked files to HEAD and deletes untracked, non-ignored files (ignored ones such as
     * node_modules are kept). Used before a new run so leftovers of a failed run are not folded into it.
     */
    public void discardUncommittedChanges() {
        try {
            if (head().isPresent()) git.reset().setMode(ResetCommand.ResetType.HARD).call();
            git.clean().setCleanDirectories(true).setIgnore(true).call();
        } catch (GitAPIException e) {
            throw new IllegalStateException("git reset/clean failed", e);
        }
    }

    /**
     * Whether the working tree differs from HEAD: modified, deleted or untracked (non-ignored) files. Without any
     * commit, any non-ignored file counts.
     */
    public boolean hasUncommittedChanges() {
        try {
            return !git.status().call().isClean();
        } catch (GitAPIException e) {
            throw new IllegalStateException("git status failed", e);
        }
    }

    /** Receives one file of a commit's tree. */
    @FunctionalInterface
    public interface TreeFileVisitor {
        void visit(String path, InputStream content) throws IOException;
    }

    /** Visits every regular file in {@code commit}'s tree (recursively); symlinks and submodules are skipped. */
    public void forEachFile(String commit, TreeFileVisitor visitor) throws IOException {
        Repository repo = git.getRepository();
        ObjectId id = repo.resolve(commit);
        if (id == null) throw new IllegalArgumentException("unknown commit " + commit);
        try (RevWalk walk = new RevWalk(repo); TreeWalk tw = new TreeWalk(repo)) {
            tw.addTree(walk.parseCommit(id).getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                FileMode mode = tw.getFileMode(0);
                if (mode != FileMode.REGULAR_FILE && mode != FileMode.EXECUTABLE_FILE) continue;
                try (InputStream in = repo.open(tw.getObjectId(0)).openStream()) {
                    visitor.visit(tw.getPathString(), in);
                }
            }
        }
    }

    private static AbstractTreeIterator baseTree(Repository repo, String commit) throws IOException {
        if (commit == null) return new EmptyTreeIterator();
        try (RevWalk walk = new RevWalk(repo); ObjectReader reader = repo.newObjectReader()) {
            CanonicalTreeParser p = new CanonicalTreeParser();
            p.reset(reader, walk.parseCommit(repo.resolve(commit)).getTree().getId());
            return p;
        }
    }

    @Override
    public void close() {
        git.close();
    }
}
