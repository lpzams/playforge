package dev.playforge.run;

import dev.playforge.config.PlayforgeProperties;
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

    /** Copies {@code src} to a temporary sibling of {@code target} first, so a failed copy leaves the target alone. */
    private static void replace(Path src, Path target) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            copyTree(src, tmp);
            deleteTree(target);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            deleteTree(tmp);
            throw new UncheckedIOException("could not copy " + src + " to " + target, e);
        }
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
