package dev.playforge.playtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.common.CancellationToken;
import dev.playforge.process.ExecResult;
import dev.playforge.process.ProcessRunner;
import dev.playforge.sandbox.docker.CliDockerOps;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.Base64;
import javax.imageio.ImageIO;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the real playtest harness (run.mjs) in the sandbox image against static fixtures. */
@Tag("docker")
class PlaytestHarnessIntegrationTest {

    static final String IMAGE = "playforge-sandbox:p4";
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void requireDocker() {
        assumeTrue(new CliDockerOps(new ProcessRunner(), "docker", System::getenv).available(), "Docker is not available");
    }

    record Run(JsonNode report, Duration elapsed) {
        boolean check(String name) {
            for (JsonNode c : report.path("checks")) if (c.path("name").asText().equals(name)) return c.path("passed").asBoolean();
            throw new AssertionError("no check named " + name + " in " + report);
        }

        String detail(String name) {
            for (JsonNode c : report.path("checks")) if (c.path("name").asText().equals(name)) return c.path("detail").asText();
            return "";
        }

        List<String> checkNames() {
            List<String> names = new ArrayList<>();
            report.path("checks").forEach(c -> names.add(c.path("name").asText()));
            return names;
        }
    }

    static Run harness(String fixture) throws Exception {
        List<String> out = new CopyOnWriteArrayList<>();
        long t0 = System.nanoTime();
        ExecResult r = new ProcessRunner().run(List.of("docker", "run", "--rm", IMAGE,
                        "node", "/opt/playtest/run.mjs", "--dist", "/opt/playtest/fixtures/" + fixture),
                Map.of(), null, Duration.ofSeconds(150), new CancellationToken(), out::add);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - t0);
        String last = null;
        for (String l : out) if (l.startsWith("{\"playtest\":")) last = l;
        assertThat(last).as("report line; stdout=%s stderr=%s", out, r.stderrTail()).isNotNull();
        return new Run(JSON.readTree(last), elapsed);
    }

    @Test
    void goodFixturePasses() throws Exception {
        Run run = harness("good");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.checkNames()).contains("load", "probe", "no_errors", "not_blank", "action:left", "action:right", "restart");
        assertThat(run.report().path("failures")).isEmpty();
    }

    /** The not-blank canvas shot is saved as the game's cover, so previews and the showcase get a thumbnail. */
    @Test
    void passingNotBlankWritesCoverIntoDist() throws Exception {
        List<String> out = new CopyOnWriteArrayList<>();
        new ProcessRunner().run(List.of("docker", "run", "--rm", IMAGE, "sh", "-c",
                        "cp -r /opt/playtest/fixtures/good /tmp/g && node /opt/playtest/run.mjs --dist /tmp/g > /dev/null"
                                + " && test -s /tmp/g/cover.png && grep -q width /tmp/g/cover.json && echo COVER_OK"),
                Map.of(), null, Duration.ofSeconds(150), new CancellationToken(), out::add);
        assertThat(out).contains("COVER_OK");
    }

    /** Screenshots are taken with window.__PLAYFORGE_HIRES__ raised, so a 3D game renders that frame at full quality. */
    @Test
    void coverIsShotWithTheHiResFlagRaised() throws Exception {
        List<String> out = new CopyOnWriteArrayList<>();
        new ProcessRunner().run(List.of("docker", "run", "--rm", IMAGE, "sh", "-c",
                        "cp -r /opt/playtest/fixtures/hires /tmp/h && node /opt/playtest/run.mjs --dist /tmp/h > /dev/null"
                                + " && echo COVER=$(base64 -w0 /tmp/h/cover.png)"),
                Map.of(), null, Duration.ofSeconds(150), new CancellationToken(), out::add);
        String b64 = out.stream().filter(l -> l.startsWith("COVER=")).findFirst().orElseThrow().substring(6);
        BufferedImage cover = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(b64)));
        // Background, away from the player and the score text: red only if the frame was drawn with the flag up.
        assertThat(cover.getRGB(cover.getWidth() - 10, cover.getHeight() / 2) & 0xffffff).isEqualTo(0xff0000);
    }

    @Test
    void brokenFixtureReportsError() throws Exception {
        Run run = harness("broken");
        assertThat(run.report().path("passed").asBoolean()).isFalse();
        assertThat(run.check("no_errors")).isFalse();
        assertThat(run.detail("no_errors")).contains("boom");
    }

    @Test
    void noProbeFixture() throws Exception {
        Run run = harness("noprobe");
        assertThat(run.check("probe")).isFalse();
        assertThat(run.detail("probe")).contains("window.__GAME_PROBE__ not found within 10s");
    }

    @Test
    void frozenFixture() throws Exception {
        Run run = harness("frozen");
        assertThat(run.check("action:left")).isFalse();
        assertThat(run.check("probe")).isTrue();
    }

    @Test
    void blankFixture() throws Exception {
        Run run = harness("blank");
        assertThat(run.check("not_blank")).isFalse();
    }

    @Test
    void hangFixtureEndsWithinTimeLimit() throws Exception {
        Run run = harness("hang");
        assertThat(run.report().path("passed").asBoolean()).isFalse();
        assertThat(run.elapsed()).isLessThan(Duration.ofSeconds(100));
    }

    /** Template-like page styling must not make an undrawn canvas look "not blank". */
    @Test
    void blankCanvasOnStyledPageFails() throws Exception {
        Run run = harness("blank-canvas");
        assertThat(run.check("not_blank")).as(run.detail("not_blank")).isFalse();
    }

    /** Something moving on its own must not count as the controls working. */
    @Test
    void autonomousMotionWithDeadControlsFails() throws Exception {
        Run run = harness("autonomous");
        assertThat(run.check("action:left")).as(run.report().toString()).isFalse();
    }

    /**
     * Snake: everything moves without input and the keys only turn it; the key it is already heading in (and the
     * reverse) does nothing. Every direction must still pass: by a change of direction, after setting up another
     * direction first.
     */
    @Test
    void steeringByDirectionChangePasses() throws Exception {
        Run run = harness("snake");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.checkNames()).contains("action:up", "action:down", "action:left", "action:right");
    }

    /**
     * Movement with acceleration and friction glides on for a moment after a key is released. The harness waits for
     * the player to stop before each baseline; otherwise the end of the glide marked the player as "moving anyway"
     * and real moves and shot recoils failed at random (a generated roguelike failed 3–5 of 8 controls).
     */
    @Test
    void glidingMovementAndShootingPass() throws Exception {
        Run run = harness("inertia");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.checkNames()).contains("action:move-left", "action:move-right", "action:shoot-up", "action:shoot-down");
    }

    /**
     * A shot that fires bullets without moving the player counts: a kind of entity that appears only while the key is
     * held. With a player present only its own changes counted before, and every shot key of a generated roguelike
     * failed.
     */
    @Test
    void shootingThatOnlySpawnsBulletsPasses() throws Exception {
        Run run = harness("shooter");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.detail("action:shoot-up")).contains("spawned: bullet");
    }

    /** A dead shot key must still fail when enemies spawn the same kind of entity on their own. */
    @Test
    void deadShootingIsNotCreditedWithTheEnemiesShots() throws Exception {
        Run run = harness("dead-shooter");
        assertThat(run.check("action:shoot-up")).as(run.report().toString()).isFalse();
        assertThat(run.check("action:move-left")).isTrue();
    }

    /** Every declared scene is entered and must leave the game playing. */
    @Test
    void declaredScenesAreChecked() throws Exception {
        Run run = harness("scenes");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.check("scene:combat")).isTrue();
    }

    /** A scene that throws, or that leaves the game not playing, fails its check. */
    @Test
    void brokenScenesFail() throws Exception {
        Run run = harness("broken-scene");
        assertThat(run.check("scene:boss")).as(run.report().toString()).isFalse();
        assertThat(run.detail("scene:boss")).contains("boss room not built");
        assertThat(run.check("scene:shop")).isFalse();
        assertThat(run.detail("scene:shop")).contains("ready");
    }

    /** A jump that lands before key release still counts. */
    @Test
    void shortJumpPasses() throws Exception {
        Run run = harness("jump");
        assertThat(run.check("action:jump")).as(run.detail("action:jump")).isTrue();
    }

    @Test
    void loadingStatusWaitsForReady() throws Exception {
        Run run = harness("loading");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
    }

    @Test
    void hangAtLoadEndsWithinTimeLimit() throws Exception {
        Run run = harness("hang-at-load");
        assertThat(run.report().path("passed").asBoolean()).isFalse();
        assertThat(run.elapsed()).isLessThan(Duration.ofSeconds(100));
    }

    /** The harness serves games with the preview's sandbox CSP, so storage use fails here, not only in preview. */
    @Test
    void storageUseFailsUnderPreviewSandbox() throws Exception {
        Run run = harness("storage");
        assertThat(run.report().path("passed").asBoolean()).isFalse();
        assertThat(run.report().toString()).containsIgnoringCase("localStorage");
    }

    /**
     * Found in live acceptance: a game declared {name:'restart', keys:['Space']} (Space only restarts after game
     * over). Lifecycle actions are covered by start()/restart(); playing them as controls forced Claude to break
     * the game design to pass.
     */
    @Test
    void lifecycleActionsAreNotPlayedAsControls() throws Exception {
        Run run = harness("lifecycle-action");
        assertThat(run.report().path("passed").asBoolean()).as(run.report().toString()).isTrue();
        assertThat(run.check("action:restart")).isTrue();
        assertThat(run.detail("action:restart")).contains("lifecycle");
    }

    @Test
    void absoluteAssetsFixtureFails() throws Exception {
        Run run = harness("absolute-assets");
        assertThat(run.report().path("passed").asBoolean()).isFalse();
        assertThat(!run.check("load") || !run.check("no_errors")).isTrue();
    }
}
