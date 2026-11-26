package dev.playforge.orchestration;

import dev.playforge.playtest.AiPlayResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PromptTemplatesTest {

    /** A twin-stick game with the diagonal diorama camera felt "strange and uncomfortable": WASD moved diagonally. */
    @Test
    void voxelGamesThePlayerSteersKeepTheFrontCamera() {
        String p = PromptTemplates.code("x");
        assertThat(p).contains("default front camera for any game the").contains("camera: 'iso'")
                .contains("never for direct control");
    }

    /**
     * Each full re-review of a big game found new details (7 → 3 → 4 blockers) and never converged. A re-review checks
     * the previous blockers and regressions; other new findings are suggestions unless they break the game.
     */
    @Test
    void reReviewChecksThePreviousBlockersAndOnlyEscalatesWhatBreaksTheGame() {
        var previous = List.of(new dev.playforge.review.ReviewIssue(dev.playforge.review.Severity.BLOCKER, "src/game.js", 12,
                "Bombs vanish when leaving a room"));
        String p = PromptTemplates.reReview("蛊途", "+x", previous);
        assertThat(p).contains("Bombs vanish when leaving a room").contains("src/game.js:12")
                .contains("was it fixed").contains("regression")
                .contains("SUGGESTION").contains("crashes");
        assertThat(p).contains("{\"issues\":[");
    }

    @Test
    void reviewTruncatesHugeDiff() {
        String review = PromptTemplates.review("p", "+x\n".repeat(100_000));
        assertThat(review.length()).isLessThan(70_000);
        assertThat(review).contains("[diff truncated]");
    }

    @Test
    void artDirectionAsksForDrawnArtWithoutExternalAssets() {
        String p = PromptTemplates.code("x", true);
        assertThat(p).contains("Art direction").contains("palette").contains("SVG")
                .contains("no external URLs").contains("particles");
        // The sandbox network only allows the model APIs and npm: a game that loads remote art breaks.
        assertThat(PromptTemplates.code("x", false)).doesNotContain("Art direction");
        assertThat(PromptTemplates.code("x")).contains("Art direction");
    }

    /** Generated art drawn as flat 2D shapes looked dated; a voxel kit gives a 3D miniature look without image files. */
    @Test
    void codePromptOffersTheVoxelKitForA3dLook() {
        String p = PromptTemplates.code("x");
        assertThat(p).contains("three").contains("src/voxel-kit.js").contains("createStage").contains("Blocks")
                .contains("tilt-shift");
    }

    @Test
    void codePromptMentionsTemplateAndProbeSdk() {
        String p = PromptTemplates.code("x");
        assertThat(p).contains("src/probe-sdk.js").contains("installProbe").contains("base: './'");
    }

    @Test
    void codersStopAtAPassingBuildAndLeaveBrowserTestingToThePlatform() {
        // A 3D game was written and built in 13 minutes; the coder then spent the rest of its 20 writing its own
        // browser bot to play the game, timed out, and the finished code was lost.
        String rules = PromptTemplates.code("x");
        assertThat(rules).contains("Stop once the game is implemented and the build passes")
                .contains("do not start browsers").contains("playtest bots");
        assertThat(PromptTemplates.fixFromReview("x", List.of())).contains("do not start browsers");
    }

    @Test
    void markupSectionGivesBoxesInCanvasPixelsAndTheImage() {
        dev.playforge.run.Markup m = new dev.playforge.run.Markup(new dev.playforge.run.Markup.Canvas(480, 320),
                java.util.List.of(new dev.playforge.run.Markup.Box(0.25, 0.125, 0.5, 0.25), new dev.playforge.run.Markup.Box(0, 0, 0.1, 0.1)));
        String p = PromptTemplates.markup(m, "/tmp/playforge/marked.png");
        assertThat(p).contains("480×320").contains("Box 1: x 120–360, y 40–120").contains("Box 2: x 0–48, y 0–32")
                .contains("/tmp/playforge/marked.png").contains("Read tool");
        assertThat(PromptTemplates.markup(m, null)).contains("could not be provided").doesNotContain("Read tool");
    }

    @Test
    void codePromptExplainsPlaytestEnvironmentLimits() {
        String p = PromptTemplates.code("x");
        assertThat(p).contains("window.addEventListener").contains("localStorage")
                .contains("Only list in-game controls");
    }

    @Test
    void reviewKeepsSmallDiffIntact() {
        String review = PromptTemplates.review("p", "+console.log('hi')");
        assertThat(review).contains("+console.log('hi')").doesNotContain("[diff truncated]");
    }

    @Test
    void playerPromptDescribesTheScriptApiAndForbidsEdits() {
        String p = PromptTemplates.player("接金币的小游戏");
        assertThat(p).contains("接金币的小游戏")
                .contains("export default async function play(t)")
                .contains("t.expect(").contains("t.waitFor(").contains("t.shot(")
                .contains("Do NOT modify any files")
                .contains("```js")
                .contains("Simplified Chinese");
    }

    /**
     * A playthrough script asserted "the player dies and the end screen shows" after standing still; it waited longer
     * than t.waitFor allows. The player must know the limit and not assert on luck.
     */
    @Test
    void playerPromptStatesTheWaitLimitAndForbidsAssertingOnLuck() {
        String p = PromptTemplates.player("x");
        assertThat(p).contains("at most 15000 ms").contains("chance");
    }

    /**
     * Told only "ai-play: 玩家血量耗尽后应进入结算页", the fixer guessed and added a mechanic (larvae swarm a player who
     * stays in a calm room) so that the script's idle player would die. The fixer now sees the script and its log and
     * is told not to change the design to satisfy a test.
     */
    @Test
    void fixFromPlaytestShowsTheAiScriptAndForbidsBendingTheDesign() {
        String p = PromptTemplates.fixFromPlaytest("蛊巢", List.of("ai-play: 玩家血量耗尽后应进入结算页"),
                "export default async function play(t) { await t.waitFor(s => s.status === 'gameover', 25000); }",
                List.of("resonances: 蚀骨"));
        assertThat(p).contains("ai-play: 玩家血量耗尽后应进入结算页")
                .contains("t.waitFor(s => s.status === 'gameover', 25000)")
                .contains("resonances: 蚀骨")
                .contains("Do not add, remove or retune game mechanics")
                .contains("the script is wrong");
        // Without an AI playthrough (hard checks only) the prompt has no script section.
        assertThat(PromptTemplates.fixFromPlaytest("x", List.of("action:left: ..."), null, List.of()))
                .doesNotContain("Playthrough script");
    }

    /**
     * The judge saw only the start room (all screenshots in the first second) and twice said difficulty and feel
     * couldn't be judged. The player is told to spend the shots mid-action and to use a shortcut to later content.
     */
    @Test
    void playerPromptAsksForScreenshotsOfTheGameInAction() {
        assertThat(PromptTemplates.player("x")).contains("main content in action").contains("shortcut the game offers")
                .contains("mid-fight");
    }

    /** Games with content past the first screen declare scenes; the player is told how to use them. */
    @Test
    void promptsCoverProbeScenes() {
        assertThat(PromptTemplates.player("x")).contains("t.scenes").contains("await t.scene(name)");
        assertThat(PromptTemplates.code("x")).contains("scenes: [{ name, enter }]");
    }

    @Test
    void judgePromptListsScreenshotsAndAsksForChineseJson() {
        String p = PromptTemplates.judge("躲陨石",
                List.of(new AiPlayResult.Shot("playtest/01-start.png", "start"), new AiPlayResult.Shot("playtest/02-hit.png", "hit")),
                List.of(new AiPlayResult.Assertion("ship moves left", true), new AiPlayResult.Assertion("game ends on hit", false)),
                List.of("dodged 3 rocks"));
        assertThat(p).contains("躲陨石")
                .contains("/workspace/dist/playtest/01-start.png (start)")
                .contains("/workspace/dist/playtest/02-hit.png (hit)")
                .contains("[passed] ship moves left").contains("[failed] game ends on hit")
                .contains("dodged 3 rocks")
                .contains("\"fit\"").contains("\"difficulty\"").contains("\"visuals\"").contains("\"feedback\"")
                .contains("Simplified Chinese")
                .contains("Do NOT modify any files");
    }

    @Test
    void continueCodeKeepsTheHalfWrittenCodeAndGivesTheReason() {
        String p = PromptTemplates.continueCode("做一个 3D 体素蛊虫游戏", "CODE step failed: claude timed out after 1200000 ms");
        assertThat(p).contains("做一个 3D 体素蛊虫游戏")
                .contains("claude timed out after 1200000 ms")
                .contains("interrupted").contains("half-finished")
                .contains("Read the existing code first").contains("Do not start over")
                .contains("npm run build")
                .contains("src/probe-sdk.js") // the project rules still apply
                .contains("Art direction");
        assertThat(PromptTemplates.continueCode("x", null)).contains("x").doesNotContain("null");
        assertThat(PromptTemplates.continueCode("x", "r", false)).doesNotContain("Art direction");
    }
}
