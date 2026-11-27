package dev.playforge.playtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.common.CancellationToken;
import dev.playforge.process.ProcessRunner;
import dev.playforge.sandbox.docker.CliDockerOps;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The sandbox image's 3D model library, end to end: a game written from the template the way the prompt asks
 * (add-assets copies models, model-kit loads and animates them on the voxel-kit stage) builds and passes the hard
 * playtest in the image's GPU-less browser.
 */
@Tag("docker")
class ModelLibraryIntegrationTest {

    static final String IMAGE = PlaytestHarnessIntegrationTest.IMAGE;

    @BeforeAll
    static void requireDocker() {
        assumeTrue(new CliDockerOps(new ProcessRunner(), "docker", System::getenv).available(), "Docker is not available");
    }

    static List<String> inImage(String script) {
        List<String> out = new CopyOnWriteArrayList<>();
        new ProcessRunner().run(List.of("docker", "run", "--rm", "--cpus", "6", IMAGE, "sh", "-c", script),
                Map.of(), null, Duration.ofSeconds(240), new CancellationToken(), out::add);
        return out;
    }

    @Test
    void theCatalogListsAnimatedCharactersAndDungeonPieces() {
        List<String> out = inImage("head -c 400 /opt/assets/CATALOG.md; echo; grep -c glb /opt/assets/catalog.json;"
                + " grep -o Spellcast_Shoot /opt/assets/CATALOG.md | head -1; ls /opt/assets/licenses");
        assertThat(String.join("\n", out)).contains("CC0", "Characters", "Spellcast_Shoot",
                "KayKit-Character-Pack-Adventures-1.0.txt", "KayKit-Dungeon-Remastered-1.0.txt");
    }

    @Test
    void addAssetsRejectsUnknownNames() {
        List<String> out = inImage("cd /template && node scripts/add-assets.mjs Mage NoSuchModel 2>&1; echo EXIT=$?; ls public/models 2>&1");
        assertThat(out).anyMatch(l -> l.contains("Unknown model(s): NoSuchModel")).contains("EXIT=1");
    }

    @Test
    void aGameUsingTheLibraryBuildsAndPassesThePlaytest() throws Exception {
        List<String> out = inImage("cp -r /template /tmp/g && cp /opt/playtest/fixtures/model-game/main.js /tmp/g/src/main.js"
                + " && cd /tmp/g && node scripts/add-assets.mjs Mage Skeleton_Minion floor_tile_large wall torch_mounted > /dev/null"
                + " && npx vite build > /tmp/build.log 2>&1 && echo MODELS $(ls dist/models)"
                + " && node /opt/playtest/run.mjs --dist /tmp/g/dist || cat /tmp/build.log");
        assertThat(out).anyMatch(l -> l.startsWith("MODELS") && l.contains("Mage.glb") && l.contains("CREDITS.txt"));
        String last = null;
        for (String l : out) if (l.startsWith("{\"playtest\":")) last = l;
        assertThat(last).as(out.toString()).isNotNull();
        JsonNode report = new ObjectMapper().readTree(last);
        assertThat(report.path("passed").asBoolean()).as(report.toString()).isTrue();
        assertThat(report.toString()).contains("\"action:cast\"", "\"not_blank\"");
    }
}
