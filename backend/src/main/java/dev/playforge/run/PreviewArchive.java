package dev.playforge.run;

import dev.playforge.config.PlayforgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * A copy of each successful version's build, so going back to it needs no rebuild. Kept next to the preview
 * root ({@code <preview-root>-versions/<projectId>/<runId>/}), outside what /preview serves.
 */
@Service
public class PreviewArchive {

    private static final Logger log = LoggerFactory.getLogger(PreviewArchive.class);

    private final Path previews;
    private final Path root;

    public PreviewArchive(PlayforgeProperties props) {
        this.previews = props.previewDir();
        this.root = previews.resolveSibling(previews.getFileName() + "-versions");
    }

    public Path dir(String projectId, long runId) {
        return root.resolve(projectId).resolve(Long.toString(runId));
    }

    public boolean exists(String projectId, long runId) {
        return Files.isRegularFile(dir(projectId, runId).resolve("index.html"));
    }

    /**
     * Copies the project's live build into this run's archive (replacing an earlier one).
     * @return false when there is no live build to archive
     */
    public boolean archiveLive(String projectId, long runId) {
        Path live = previews.resolve(projectId);
        if (!Files.isRegularFile(live.resolve("index.html"))) return false;
        replace(live, dir(projectId, runId));
        return true;
    }

    /** Copies one version's archive to another run (the RESTORE run that brought it back). */
    public void copy(String projectId, long fromRunId, long toRunId) {
        replace(dir(projectId, fromRunId), dir(projectId, toRunId));
    }

    /** Replaces the project's live build with a version's archive. */
    public void putLive(String projectId, long runId) {
        replace(dir(projectId, runId), previews.resolve(projectId));
    }

    public void delete(String projectId, long runId) {
        deleteTree(dir(projectId, runId));
    }

    /** A copy of a project's live build taken before replacing it; closing it deletes the copy. */
    public record LiveBackup(Path dir) implements AutoCloseable {
        boolean empty() {
            return dir == null;
        }

        /** Deletes the copy; a failure is only logged (it is outside what /preview serves). */
        @Override
        public void close() {
            if (dir == null) return;
            try {
                deleteTree(dir);
            } catch (UncheckedIOException e) {
                log.warn("could not delete the live preview backup {}: {}", dir, e.getMessage());
            }
        }
    }

    /** Copies the project's live build aside (outside what /preview serves); an empty backup when there is none. */
    public LiveBackup backupLive(String projectId) {
        Path live = previews.resolve(projectId);
        if (!Files.isDirectory(live)) return new LiveBackup(null);
        Path dir = root.resolve(projectId).resolve(".live-backup-" + UUID.randomUUID());
        try {
            copyTree(live, dir);
        } catch (IOException e) {
            deleteTree(dir);
            throw new UncheckedIOException("could not back up " + live, e);
        }
        return new LiveBackup(dir);
    }

    /** Puts a backed-up live build back; for an empty backup, removes the live build (there was none). */
    public void restoreLive(String projectId, LiveBackup backup) {
        Path live = previews.resolve(projectId);
        if (backup.empty()) deleteTree(live);
        else replace(backup.dir(), live);
    }

    /**
     * Copies {@code src} to a temporary sibling of {@code target}, renames the old target aside, moves the copy in,
     * then deletes the old one. A failed copy or rename leaves the target as it was: on Windows a locked file makes a
     * directory rename fail as a whole, while deleting the target in place could leave it half-deleted.
     */
    private void replace(Path src, Path target) {
        String id = UUID.randomUUID().toString();
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + id);
        Path aside = target.resolveSibling(target.getFileName() + ".old-" + id);
        try {
            copyTree(src, tmp);
        } catch (IOException e) {
            deleteTree(tmp);
            throw new UncheckedIOException("could not copy " + src + " to " + target, e);
        }
        boolean hadTarget = Files.exists(target);
        try {
            if (hadTarget) move(target, aside);
        } catch (IOException e) {
            deleteTree(tmp);
            throw new UncheckedIOException("could not move " + target + " aside", e);
        }
        try {
            move(tmp, target);
        } catch (IOException e) {
            try {
                if (hadTarget) move(aside, target);
            } catch (IOException back) {
                e.addSuppressed(back);
            }
            deleteTree(tmp);
            throw new UncheckedIOException("could not move the new copy into " + target, e);
        }
        if (hadTarget) {
            try {
                deleteTree(aside);
            } catch (UncheckedIOException e) {
                log.warn("could not delete the replaced {}: {}", aside, e.getMessage());
            }
        }
    }

    /** One directory rename (overridable so tests can make it fail). */
    void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void copyTree(Path src, Path target) throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path to = target.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(to);
                else Files.copy(p, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) Files.deleteIfExists(p);
        } catch (IOException e) {
            throw new UncheckedIOException("could not delete " + dir, e);
        }
    }
}
