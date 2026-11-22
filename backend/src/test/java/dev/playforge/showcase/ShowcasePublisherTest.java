package dev.playforge.showcase;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShowcasePublisherTest {

    @TempDir Path repo;

    final List<List<String>> commands = new ArrayList<>();
    final List<Path> dirs = new ArrayList<>();
    ShowcaseRunner.Outcome next = new ShowcaseRunner.Outcome(0, List.of(), false);
    final ShowcaseRunner fake = (cmd, dir, timeout) -> {
        commands.add(cmd);
        dirs.add(dir);
        return next;
    };

    Path script() throws Exception {
        Path s = repo.resolve("showcase/export.mjs");
        Files.createDirectories(s.getParent());
        Files.writeString(s, "// fake");
        return s;
    }

    ShowcasePublisher publisher(Boolean enabled, String script, String node, String siteUrl, String port) {
        MockEnvironment env = new MockEnvironment();
        if (port != null) env.setProperty("local.server.port", port);
        env.setProperty("server.port", "8090");
        return new ShowcasePublisher(new ShowcaseProperties(enabled, script, node, siteUrl), fake, env);
    }

    @Test
    void buildsTheCommandFromTheRepoRoot() throws Exception {
        Path s = script();
        ShowcasePublisher.Published p = publisher(null, s.toString(), null, null, "18123").publish("abc123", "接金币");
        assertThat(commands).containsExactly(List.of("node", "showcase/export.mjs", "--api", "http://localhost:18123",
                "--add", "abc123"));
        assertThat(dirs).containsExactly(repo.toAbsolutePath().normalize());
        assertThat(p.slug()).isEqualTo("abc123");
        assertThat(p.pushHint()).isEqualTo("git add showcase/site\ngit commit -m \"showcase: add 接金币\"\ngit push");
        assertThat(p.siteUrl()).isEqualTo("https://lpzams.github.io/playforge/");
    }

    @Test
    void configurableNodeAndSiteUrl() throws Exception {
        Path s = script();
        ShowcasePublisher.Published p = publisher(true, s.toString(), "C:/node/node.exe", "https://example.org/x/", null)
                .publish("p1", "名字\"带引号");
        assertThat(commands.getFirst().getFirst()).isEqualTo("C:/node/node.exe");
        assertThat(commands.getFirst()).contains("http://localhost:8090");
        assertThat(p.siteUrl()).isEqualTo("https://example.org/x/");
        assertThat(p.pushHint()).contains("\"showcase: add 名字 带引号\"");
    }

    /** Three lines (no '&&', which Windows PowerShell 5.1 can't parse), nothing either shell could expand. */
    @Test
    void pushHintIsThreeLinesSafeInBashAndPowerShell() {
        String[] lines = ShowcasePublisher.pushHint("p1", "躲陨石 v2_final-cut").split("\n");
        assertThat(lines).containsExactly("git add showcase/site", "git commit -m \"showcase: add 躲陨石 v2_final-cut\"",
                "git push");
    }

    @Test
    void gameNameIsSanitisedInThePushHint() {
        assertThat(ShowcasePublisher.pushHint("p1", "a$(rm -rf /)b")).contains("\"showcase: add a rm -rf b\"");
        assertThat(ShowcasePublisher.pushHint("p1", "`whoami`游戏")).contains("\"showcase: add whoami 游戏\"");
        assertThat(ShowcasePublisher.pushHint("p1", "x; rm -rf ~ | cat")).contains("\"showcase: add x rm -rf cat\"");
        assertThat(ShowcasePublisher.pushHint("p1", "\"'引号'\" $HOME ${x} %PATH%")).contains("\"showcase: add 引号 HOME x PATH\"");
        assertThat(ShowcasePublisher.pushHint("p1", "a\nb\tc")).contains("\"showcase: add a b c\"");
        // nothing left: the project id stands in
        assertThat(ShowcasePublisher.pushHint("abc123", "$();`|\"")).contains("\"showcase: add abc123\"");
        assertThat(ShowcasePublisher.pushHint("abc123", "   ")).contains("\"showcase: add abc123\"");
        for (String evil : new String[]{"$(id)", "`id`", "a;b", "a|b", "a&b", "'a'", "\"a\"", "$x", "a>b", "a<b", "(a)",
                "{a}", "a\\b", "@a", "#a", "a’b“c”", "a–b"}) {
            String[] lines = ShowcasePublisher.pushHint("p", evil).split("\n");
            assertThat(lines).hasSize(3);
            String message = lines[1].substring("git commit -m \"".length(), lines[1].length() - 1);
            assertThat(message).as(evil).matches("showcase: add [\\p{L}\\p{Nd} _-]+");
        }
    }

    @Test
    void disabledOrMissingScriptIsNotFound() throws Exception {
        Path s = script();
        assertThatThrownBy(() -> publisher(false, s.toString(), null, null, null).checkAvailable())
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> publisher(true, repo.resolve("nope/export.mjs").toString(), null, null, null).checkAvailable())
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> publisher(false, s.toString(), null, null, null).publish("p", "n"))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(commands).isEmpty();
    }

    @Test
    void failureCarriesTheLastTenLines() throws Exception {
        Path s = script();
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= 12; i++) out.add("l" + i);
        out.add("   ");
        next = new ShowcaseRunner.Outcome(2, out, false);
        assertThatThrownBy(() -> publisher(true, s.toString(), null, null, null).publish("p", "n"))
                .isInstanceOfSatisfying(ShowcaseFailedException.class, e -> {
                    assertThat(e.output()).isEqualTo(String.join("\n", out.subList(2, 12)));
                    assertThat(e.getMessage()).contains("2");
                });
    }

    @Test
    void defaultScriptIsBesideTheBackend() {
        ShowcaseProperties p = new ShowcaseProperties(null, null, null, null);
        assertThat(p.enabled()).isTrue();
        assertThat(p.scriptPath()).isEqualTo(Path.of("../showcase/export.mjs").toAbsolutePath().normalize());
        assertThat(p.nodeCommand()).isEqualTo("node");
        assertThat(p.site()).isEqualTo("https://lpzams.github.io/playforge/");
        assertThat(Duration.ofMinutes(2)).isEqualTo(ShowcasePublisher.TIMEOUT);
    }
}
