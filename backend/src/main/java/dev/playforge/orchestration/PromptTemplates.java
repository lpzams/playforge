package dev.playforge.orchestration;

import dev.playforge.playtest.AiPlayResult;
import dev.playforge.review.ReviewIssue;
import dev.playforge.run.Markup;

import java.util.List;
import java.util.stream.Collectors;

/** Prompts sent to the coder, reviewer, player and judge agents. User text is embedded verbatim. */
public final class PromptTemplates {

    private PromptTemplates() {
    }

    private static final String GAME_RULES = """
            Project rules:
            - The working directory is a Vite project. A new project starts from a small working starter game
              (index.html, src/main.js, src/probe-sdk.js, vite.config.js); replace the game, keep the structure.
              Dependencies are preinstalled (vite, phaser, three); you may `import Phaser from 'phaser'` or
              `import * as THREE from 'three'`. src/voxel-kit.js is a ready kit for a 3D voxel look and
              src/model-kit.js loads ready-made animated 3D characters and dungeon pieces (see below).
            - Keep each concern in its own module under src/.
            - If GAME.md exists, read it first: the platform's record of what every earlier version of this game
              asked for and what its playtest verified. Keep all of it working unless the new request changes it.
              Do not edit GAME.md: the platform rewrites it after every version and reverts any change.
            - Do not change vite.config.js: it must keep base: './' (the game is served from a sub-path).
            - Every game MUST call installProbe() from src/probe-sdk.js (window.__GAME_PROBE__, version 1):
              getState() -> { status: 'loading'|'ready'|'playing'|'paused'|'gameover', score: number,
                              entities: [{ id, type, x, y }] }, actions: [{ name, keys: [...] }] (KeyboardEvent.code
              names such as 'ArrowLeft', 'Space'), start(), restart(). Use probeEvent(type, data) for game events.
            - Keep the probe in sync with the real game state. An automated playtest builds the game
              (npm run build), presses every declared action's keys and expects the player's entities (position
              or count) or the status to change, checks the canvas is not blank, that there are no console
              errors, and that restart() returns to 'ready' or 'playing'.
            - Only list in-game controls in actions (move, jump, shoot...): keys that act while the status is
              'playing'. Starting and restarting are covered by start()/restart(), not by actions.
            - If the game's main content lies past the first screen (more rooms, levels, waves, a boss, a shop),
              also pass scenes: [{ name, enter }] to installProbe: shortcuts like a developer's debug menu, e.g.
              'combat' (a fight already under way, enemies on screen), 'boss'. enter() sets the game up there in
              'playing'. The automated player uses them to reach and screenshot that content, which it would never
              find by walking blindly; each one is checked to enter without errors. Players never see them.
            - Listen for keyboard input with window.addEventListener('keydown'/'keyup') (the playtest does not focus
              any element). Make short actions (jump, shoot) visible in the probe while the key is held.
            - The game runs in a sandboxed origin: localStorage, sessionStorage, IndexedDB and cookies throw.
              Keep all state in memory.
            - Run `npm run build` before you finish and fix any error it reports.
            - Stop once the game is implemented and the build passes. The platform runs the browser playtests after
              you: do not start browsers, write your own browser automation, playtest bots or screenshot scripts,
              and do not tune the game by watching such runs. Your time is limited, and work that is still running
              when it runs out is lost.
            """;

    /**
     * Makes generated games look designed rather than like flat rectangles. Art has to be drawn: the sandbox network
     * only reaches the model APIs and npm, and the game is served offline from a sandboxed origin.
     */
    private static final String ART_DIRECTION = """
            Art direction (the game should look designed, not like placeholder boxes):
            - Pick one coherent palette of 4-6 colors that fits the theme and use it everywhere (background, sprites,
              HUD, screens).
            - Give the background depth: a gradient, a subtle pattern or parallax layers, not a flat fill.
            - Draw the player, enemies and items as recognizable sprites, not plain rectangles or circles: inline
              SVG strings turned into images (data URLs) or textures generated at startup (e.g. Phaser
              Graphics.generateTexture), kept in their own module such as src/art.js.
            - There are no external assets: no external URLs, no image/font/audio downloads (the network is blocked
              and the game must work offline). Everything is drawn in code or written as inline SVG, except models
              from the sandbox's 3D model library (below), which are copied into the project.
            - Add feedback that makes actions feel good: particles when something is hit or collected, a short
              screen shake or flash on damage, small squash/bounce animations.
            - Style the HUD and the start / game-over screens: readable type, the palette, a clear call to action.
            - Keep it light: the game must stay smooth and the canvas must not be blank at any moment.
            - For a 3D game with characters and fighting (dungeons, fantasy, action, RPG), use the 3D model library:
              polished CC0 characters (knights, mages, rogues, barbarians, skeletons) rigged with dozens of
              animations, and modular dungeon pieces (walls, floors, doors, torches, barrels, chests...). Read
              /opt/assets/CATALOG.md, copy what you use with `node scripts/add-assets.mjs <name>...` (only what
              the game uses) and follow the comment at the top of src/model-kit.js: createStage from voxel-kit with
              projection: 'perspective' and tiltShift: false, preload() before starting, prop() for pieces,
              character() for anything that moves. Every action must show on the character: attacks and spells
              play an attack or cast clip, taking damage plays Hit_A/Hit_B, dying plays a Death clip, moving plays
              a Walking/Running clip, standing plays Idle; never slide a character around in one pose. Turn
              characters to face where they move or aim. Hits use character.flash() and variants (bosses, elites)
              character.tint(); never edit model materials by hand. Frame the action: call
              stage.follow(player.position, { bounds: { minX, maxX, minZ, maxZ } }) every frame with the current
              room's extent (walls included), so the camera follows the player without showing the void past the
              walls; view about 6-7 so a character is roughly a fifth of the screen tall; a boss at most about
              1.6 times a normal character, never filling the screen; nothing tall between the camera and the
              player (near walls low, props against walls).
              Light rooms warmly (a few torch PointLights, at most 6) and keep the HUD as 2D over the 3D view.
            - When the request asks for a voxel, blocky or miniature (diorama) look, build the world with
              src/voxel-kit.js (Three.js; read the comment at its top first): createStage gives the camera,
              sun and soft shadows, bloom and the tilt-shift blur. Keep its default front camera for any game the
              player steers (movement keys then match screen directions); camera: 'iso' (the diagonal diorama
              view) only for scenes to look at or manage, never for direct control. Keep the tilt-shift light and
              the play area unblurred and clear of the HUD. textures()/materials() give pixel-art block
              textures; Blocks batches static blocks (rooms, terrain, props) into a few draw calls; voxelFigure,
              voxelTree and voxelWater are starting points for characters, plants and water. Build characters,
              enemies and props from several small blocks with their own colours and details, not single cubes.
              Keep the HUD as 2D text over the 3D view (a second transparent canvas or DOM elements on top), and
              report entities in the probe by their world x and z. The playtest browser has no GPU: keep static
              geometry in Blocks, avoid thousands of separate meshes, and keep the shadow map at 1024.
            """;

    public static String code(String instruction) {
        return code(instruction, true);
    }

    /** @param artDirection append the art direction (configurable so its effect can be measured by the evaluation) */
    public static String code(String instruction, boolean artDirection) {
        return """
                You are building a small browser game.

                Player request (verbatim):
                <<<
                %s
                >>>

                %s%s
                Implement the request completely in the current directory.
                """.formatted(instruction, GAME_RULES, artDirection ? ART_DIRECTION : "");
    }

    public static String continueCode(String instruction, String reason) {
        return continueCode(instruction, reason, true);
    }

    /**
     * For a run that writes on from code an earlier attempt left half-finished ("接着写"), e.g. when that attempt hit
     * the step time limit: same rules as {@link #code}, but keep and complete what is there instead of starting over.
     * @param reason why the earlier attempt stopped (its run's error), or null when unknown
     */
    public static String continueCode(String instruction, String reason, boolean artDirection) {
        String why = reason == null || reason.isBlank() ? "" : "It stopped because: " + reason.strip() + "\n";
        return """
                You are building a small browser game.

                Player request (verbatim):
                <<<
                %s
                >>>

                %s%s
                An earlier attempt at this request was interrupted before it finished writing the code.
                %sThe files in the current directory are its half-finished work.
                Read the existing code first and keep what is already written and working. Then complete what the
                request still needs, fix whatever is broken or unfinished, and make sure `npm run build` passes.
                Do not start over and do not rewrite working parts from scratch: the time limit that interrupted the
                earlier attempt applies to you too, so spend it on what is missing.
                """.formatted(instruction, GAME_RULES, artDirection ? ART_DIRECTION : "", why);
    }

    /**
     * Appended to coder prompts of a request with marked areas.
     * @param imagePath where the marked screenshot is in the sandbox, or null when it could not be provided
     */
    public static String markup(Markup m, String imagePath) {
        StringBuilder sb = new StringBuilder("""

                The player pointed at areas of the running game. Canvas: %d×%d px, the coordinate space of the
                game code (x to the right, y down from the top-left corner).
                """.formatted(m.canvas().width(), m.canvas().height()));
        for (int i = 0; i < m.boxes().size(); i++) {
            int[] p = m.boxes().get(i).pixels(m.canvas());
            sb.append("- Box %d: x %d–%d, y %d–%d%n".formatted(i + 1, p[0], p[2], p[1], p[3]));
        }
        sb.append(imagePath != null
                ? """
                  A screenshot with these numbered red boxes is at %s (it may be scaled up from the canvas size).
                  Open it with the Read tool before changing anything. The request may refer to a box by its
                  number (for example "框 1" or "1"). The red boxes are annotations, not part of the game.
                  """.formatted(imagePath)
                : "The screenshot could not be provided; rely on the coordinates.\n");
        sb.append("Change what the request asks for in and around these areas; keep the rest of the game as it is.\n");
        return sb.toString();
    }

    public static String fixFromReview(String instruction, List<ReviewIssue> blockers) {
        String issues = blockers.stream()
                .map(i -> "- " + (i.file() == null ? "" : i.file() + (i.line() == null ? "" : ":" + i.line()) + " ") + i.message())
                .collect(Collectors.joining("\n"));
        return """
                A code reviewer found blocking problems in the game you are building.

                Original request (verbatim):
                <<<
                %s
                >>>

                Blocking issues:
                %s

                %s
                Fix these issues with minimal, targeted changes. Do not rewrite unrelated files.
                """.formatted(instruction, issues, GAME_RULES);
    }

    public static String fixFromPlaytest(String instruction, List<String> failures) {
        return fixFromPlaytest(instruction, failures, null, List.of());
    }

    /** Largest playthrough script quoted to the fixer. */
    static final int MAX_SCRIPT_CHARS = 12_000;

    /**
     * @param aiScript the AI playthrough script whose assertions produced the "ai-play:" failures (null when the AI
     *                 player did not run): the fixer sees what was actually tested instead of guessing
     * @param aiLog    what that script logged
     */
    public static String fixFromPlaytest(String instruction, List<String> failures, String aiScript, List<String> aiLog) {
        String list = failures.stream().map(f -> "- " + f).collect(Collectors.joining("\n"));
        String script = "";
        if (aiScript != null && !aiScript.isBlank() && failures.stream().anyMatch(f -> f.startsWith("ai-play:"))) {
            String code = aiScript.length() > MAX_SCRIPT_CHARS ? aiScript.substring(0, MAX_SCRIPT_CHARS) + "\n// [truncated]" : aiScript;
            String logLines = aiLog == null || aiLog.isEmpty() ? "- (none)"
                    : aiLog.stream().map(l -> "- " + l).collect(Collectors.joining("\n"));
            script = """

                    Failures starting with "ai-play:" are assertions of this playthrough script, written by another AI
                    from your code and run against your build while the harness reads the state between steps
                    (t.waitFor waits at most 15000 ms whatever it asks for).

                    Playthrough script:
                    ```js
                    %s
                    ```
                    Its log:
                    %s

                    Read the script before changing anything. Fix real bugs in the game.
                    Do not add, remove or retune game mechanics only so that the script passes (for example spawning
                    enemies so that an idle player dies, or pushing the player so that a movement shows up): the game
                    must stay as the request designed it. If the script is wrong or depends on chance, leave the game
                    as designed and say so in your reply, naming the assertion.
                    """.formatted(code, logLines);
        }
        return """
                An automated playtest of the game you are building failed.

                Original request (verbatim):
                <<<
                %s
                >>>

                Playtest failures:
                %s
                %s
                %s
                Find the cause of each failure and fix it with targeted changes.
                """.formatted(instruction, list, script, GAME_RULES);
    }

    public static String review(String instruction, String diff) {
        return """
                You are reviewing changes to a small browser game. Do not modify any files.

                Original request (verbatim):
                <<<
                %s
                >>>

                Changes (unified diff):
                %s

                Check correctness, whether the request is fulfilled, and whether window.__GAME_PROBE__ is implemented
                and kept in sync with the game state. If GAME.md exists, it lists what earlier versions asked for:
                a change that removes or breaks one of those features without the request asking for it is a
                regression.

                Reply with ONLY this JSON (no other text):
                {"issues":[{"severity":"BLOCKER|SUGGESTION","file":"path","line":123,"message":"..."}]}
                BLOCKER = the game is broken, the request is not fulfilled, or the probe API is missing/wrong.
                SUGGESTION = nice-to-have improvement. Return {"issues":[]} when there is nothing to report.
                """.formatted(instruction, diff.isBlank() ? "(no changes)" : truncateDiff(diff));
    }

    /**
     * A later review round, after a fix. Reviewing everything again found new, ever finer details each round on big
     * games (7 → 3 → 4 blockers) and never converged; this round checks the previous blockers and what the fix broke.
     * New findings that do not break the game are reported as suggestions, so the loop ends.
     */
    public static String reReview(String instruction, String diff, List<ReviewIssue> previousBlockers) {
        String previous = previousBlockers.isEmpty() ? "- (none)" : previousBlockers.stream()
                .map(i -> "- " + (i.file() == null ? "" : i.file() + (i.line() == null ? "" : ":" + i.line()) + " ") + i.message())
                .collect(Collectors.joining("\n"));
        return """
                You are re-reviewing a small browser game after the developer fixed the blockers of the previous
                review. Do not modify any files.

                Original request (verbatim):
                <<<
                %s
                >>>

                Blockers of the previous review:
                %s

                Changes so far (unified diff):
                %s

                Check, in this order:
                1. Each previous blocker: was it fixed? Report one that was not fixed (or only partly) as a BLOCKER.
                2. Did the fix introduce a regression (something that worked before and is broken now)? BLOCKER.
                3. Anything else is new: report it as a BLOCKER only if the game crashes or cannot be played, a
                   feature the request asks for is missing entirely, or window.__GAME_PROBE__ is missing/wrong;
                   every other new finding (edge cases, timing details, polish) is a SUGGESTION.

                Reply with ONLY this JSON (no other text):
                {"issues":[{"severity":"BLOCKER|SUGGESTION","file":"path","line":123,"message":"..."}]}
                Return {"issues":[]} when there is nothing to report.
                """.formatted(instruction, previous, diff.isBlank() ? "(no changes)" : truncateDiff(diff));
    }

    /** The AI player: reads the game and writes a playthrough that the harness runs and records. */
    public static String player(String instruction) {
        return """
                You are a QA player for a small browser game in the current directory. Do NOT modify any files.

                Player request (verbatim):
                <<<
                %s
                >>>

                First read the game's source (start with src/) to learn the probe state (window.__GAME_PROBE__:
                status, score, entities), the declared actions and their keys, and how the game reacts to them.

                Then write ONE JavaScript module that plays a real round of this game the way a player would and
                checks the acceptance criteria the request implies (for example: the controls move the player,
                scoring works, losing ends the game, restart starts a new round). It runs in Node, not in the page,
                with this API:

                export default async function play(t) {
                  // t.actions                    -> [{ name, keys }]
                  // await t.state()              -> { status, score, entities: [{ id, type, x, y }] }
                  // await t.start(); await t.restart();
                  // t.scenes                     -> names of the game's shortcuts into its content (may be empty)
                  // await t.scene(name)          jump into one, e.g. a fight already under way; the game is 'playing'
                  // await t.press(keys, ms)      hold KeyboardEvent.code keys ('ArrowLeft' or ['Space']), default 150 ms
                  // await t.down(keys); await t.up(keys); await t.wait(ms)
                  // await t.waitFor(state => boolean, ms)  -> true if it became true within ms (default 3000,
                  //                                          at most 15000 ms: longer asks are cut to 15000)
                  // t.expect(condition, message) records an assertion; the message says what SHOULD happen
                  // await t.shot(label)          screenshot (at most 4): take them at interesting moments
                  // t.log(message)
                }

                Rules:
                - Assert only what the request asks for or what any game of this kind must do. Prefer
                  t.waitFor with generous timeouts over fixed waits; never assert exact timings or positions.
                - Do not assert on chance: an outcome that only happens if enemies happen to hit an idle player (dying,
                  losing a heart) is not a check of the game. Make it happen with the controls, or leave it out.
                - If GAME.md exists, it lists what earlier versions of this game asked for and verified. Spend one or
                  two assertions on an earlier feature this request does not change, to catch a regression.
                - Write 3 to 8 assertions; write each message as a short sentence in Simplified Chinese that says
                  what should happen (for example "按 → 键后篮子向右移动").
                - The screenshots are all a judge will see of the game, so spend them on its main content in action:
                  play with the controls held (move and shoot) and shoot while enemies, bullets or effects are on
                  screen, not only at the start and end. If t.scenes is not empty, use them: enter the fight or boss
                  scenes, play a few seconds with the controls held, and screenshot mid-fight. Without scenes, use any
                  shortcut the game offers to later content (a key or menu that starts a boss fight or a later level).
                - Finish within 40 seconds. Do not import anything and do not touch the DOM.

                Reply with ONLY the module in a ```js code block.
                """.formatted(instruction);
    }

    /** The judge: scores how fun the game is from the playthrough's screenshots. Report only. */
    public static String judge(String instruction, List<AiPlayResult.Shot> shots, List<AiPlayResult.Assertion> assertions,
                               List<String> log) {
        String shotList = shots.stream().map(s -> "- /workspace/dist/" + s.file() + " (" + s.label() + ")")
                .collect(Collectors.joining("\n"));
        String checks = assertions.isEmpty() ? "- (none)" : assertions.stream()
                .map(a -> "- [" + (a.passed() ? "passed" : "failed") + "] " + a.message()).collect(Collectors.joining("\n"));
        String notes = log.isEmpty() ? "- (none)" : log.stream().map(l -> "- " + l).collect(Collectors.joining("\n"));
        return """
                You are judging how fun a small browser game is, from screenshots of an automated playthrough.
                Do NOT modify any files.

                Player request (verbatim):
                <<<
                %s
                >>>

                Screenshots (open each one with your Read tool, in this order):
                %s
                (They come from a test browser without a GPU: a 3D game there renders without shadows. Players see the
                shadows; do not mark visuals down for their absence.)

                What the automated player checked:
                %s

                Playthrough notes:
                %s

                Score each dimension from 1 (poor) to 5 (great):
                - fit: does the game match the request?
                - difficulty: is the challenge reasonable (neither trivial nor impossible)?
                - visuals: is it readable and pleasant to look at?
                - feedback: does the game clearly react to the player (score, effects, game-over screen)?

                Reply with ONLY this JSON (no other text); write summary and suggestions in Simplified Chinese:
                {"scores":{"fit":3,"difficulty":3,"visuals":3,"feedback":3},"summary":"一句话评价","suggestions":["至多 3 条具体改进建议"]}
                """.formatted(instruction, shotList, checks, notes);
    }

    /** Keeps review prompts within model context: diffs longer than this are cut. */
    static final int MAX_REVIEW_DIFF_CHARS = 60_000;

    private static String truncateDiff(String diff) {
        if (diff.length() <= MAX_REVIEW_DIFF_CHARS) return diff;
        return diff.substring(0, MAX_REVIEW_DIFF_CHARS) + "\n[diff truncated]";
    }
}
