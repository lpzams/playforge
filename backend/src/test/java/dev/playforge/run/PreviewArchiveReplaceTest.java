package dev.playforge.run;

import dev.playforge.config.PlayforgeProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Replacing the live preview never leaves it half-deleted, and a backup of it can be put back. */
class PreviewArchiveReplaceTest {

    @TempDir Path tmp;
    Path previews;
    PlayforgeProperties props;

    /** Fails the n-th directory move (1-based); 0 = never. */
    static class FailingArchive extends PreviewArchive {
        int failOn;
        int moves;

        FailingArchive(PlayforgeProperties props, int failOn) {
            super(props);
            this.failOn = failOn;
        }

        @Override
        void move(Path from, Path to) throws IOException {
            if (++moves == failOn) throw new IOException("locked: " + from);
            super.move(from, to);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        previews = tmp.resolve("previews");
        props = new PlayforgeProperties(tmp.resolve("ws").toString(), null, null, null, previews.toString(), null, null);
    }

    static void writeBuild(Path dir, String version) throws IOException {
        Files.createDirectories(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), version);
        Files.writeString(dir.resolve("assets/game.js"), "// " + version);
    }

    List<String> previewEntries() throws IOException {
        try (Stream<Path> s = Files.list(previews)) {
            return s.map(p -> p.getFileName().toString()).toList();
        }
    }

    @Test
    void putLiveReplacesTheLiveBuildAndLeavesNothingBehind() throws Exception {
        PreviewArchive archive = new PreviewArchive(props);
        writeBuild(previews.resolve("p1"), "v1");
        Files.writeString(previews.resolve("p1/only-in-v1.js"), "x");
        writeBuild(archive.dir("p1", 2), "v2");

        archive.putLive("p1", 2);

        assertThat(Files.readString(previews.resolve("p1/index.html"))).isEqualTo("v2");
        assertThat(previews.resolve("p1/only-in-v1.js")).doesNotExist();
        assertThat(previewEntries()).containsExactly("p1");
    }

    @Test
    void failingToMoveTheNewBuildInPutsTheOldOneBack() throws Exception {
        FailingArchive archive = new FailingArchive(props, 2); // 1: old build aside, 2: new build in
        writeBuild(previews.resolve("p1"), "v1");
        writeBuild(archive.dir("p1", 2), "v2");

        assertThatThrownBy(() -> archive.putLive("p1", 2)).hasMessageContaining("p1");

        assertThat(Files.readString(previews.resolve("p1/index.html"))).isEqualTo("v1");
        assertThat(Files.readString(previews.resolve("p1/assets/game.js"))).isEqualTo("// v1");
        assertThat(previewEntries()).containsExactly("p1");
    }

    @Test
    void failingToMoveTheOldBuildAsideLeavesItAlone() throws Exception {
        FailingArchive archive = new FailingArchive(props, 1);
        writeBuild(previews.resolve("p1"), "v1");
        writeBuild(archive.dir("p1", 2), "v2");

        assertThatThrownBy(() -> archive.putLive("p1", 2)).hasMessageContaining("p1");

        assertThat(Files.readString(previews.resolve("p1/index.html"))).isEqualTo("v1");
        assertThat(previewEntries()).containsExactly("p1");
    }

    @Test
    void aBackupOfTheLiveBuildCanBePutBack() throws Exception {
        PreviewArchive archive = new PreviewArchive(props);
        writeBuild(previews.resolve("p1"), "v1");
        Files.writeString(previews.resolve("p1/only-in-v1.js"), "x");
        writeBuild(archive.dir("p1", 2), "v2");

        try (PreviewArchive.LiveBackup backup = archive.backupLive("p1")) {
            archive.putLive("p1", 2);
            assertThat(Files.readString(previews.resolve("p1/index.html"))).isEqualTo("v2");

            archive.restoreLive("p1", backup);

            assertThat(Files.readString(previews.resolve("p1/index.html"))).isEqualTo("v1");
            assertThat(previews.resolve("p1/only-in-v1.js")).exists();
        }
        assertThat(previewEntries()).containsExactly("p1"); // the backup is not under the served root
    }

    @Test
    void restoringABackupOfNoLiveBuildRemovesTheLiveBuild() throws Exception {
        PreviewArchive archive = new PreviewArchive(props);
        writeBuild(archive.dir("p1", 2), "v2");

        try (PreviewArchive.LiveBackup backup = archive.backupLive("p1")) {
            archive.putLive("p1", 2);
            archive.restoreLive("p1", backup);
        }
        assertThat(previews.resolve("p1")).doesNotExist();
    }

    @Test
    void closingTheBackupDeletesIt() throws Exception {
        PreviewArchive archive = new PreviewArchive(props);
        writeBuild(previews.resolve("p1"), "v1");
        Path dir;
        try (PreviewArchive.LiveBackup backup = archive.backupLive("p1")) {
            dir = backup.dir();
            assertThat(dir.resolve("index.html")).exists();
        }
        assertThat(dir).doesNotExist();
    }
}
