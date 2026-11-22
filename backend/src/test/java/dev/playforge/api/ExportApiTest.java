package dev.playforge.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.showcase.ShowcaseRunner;
import dev.playforge.workspace.GitWorkspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P8-4: downloading a version (source / built game) and adding a game to the showcase. */
@SpringBootTest(properties = {
        "playforge.showcase.script=${java.io.tmpdir}/playforge-test-repo/showcase/export.mjs",
        "playforge.showcase.node=node-test"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExportApiTest {

    static final Path SCRIPT = Path.of(System.getProperty("java.io.tmpdir"), "playforge-test-repo", "showcase", "export.mjs")
            .toAbsolutePath().normalize();

    /** Records commands instead of running node. */
    static class FakeRunner implements ShowcaseRunner {
        final List<List<String>> commands = new ArrayList<>();
        final List<Path> dirs = new ArrayList<>();
        final List<Duration> timeouts = new ArrayList<>();
        Outcome next = new Outcome(0, List.of("ok"), false);

        @Override
        public synchronized Outcome run(List<String> command, Path workingDir, Duration timeout) {
            commands.add(command);
            dirs.add(workingDir);
            timeouts.add(timeout);
            return next;
        }
    }

    @TestConfiguration
    static class FakeRunnerConfig {
        @Bean
        @Primary
        FakeRunner fakeShowcaseRunner() {
            return new FakeRunner();
        }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlayforgeProperties props;
    @Autowired PreviewArchive archive;
    @Autowired RunStore store;
    @Autowired FakeRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(SCRIPT.getParent());
        Files.writeString(SCRIPT, "// fake");
        synchronized (runner) {
            runner.commands.clear();
            runner.dirs.clear();
            runner.timeouts.clear();
            runner.next = new ShowcaseRunner.Outcome(0, List.of("ok"), false);
        }
    }

    record Fixture(String projectId, long run1, long run2) {}

    /** Two SUCCEEDED versions with real commits; v2 is live (preview dir), only v1 has an archive. */
    Fixture project() throws Exception {
        String projectId = store.createProject("一个接金币小游戏：玩家左右移动篮子", "一个接金币小游戏：玩家左右移动篮子").getId();
        Path ws = props.workspaceDir().resolve(projectId);
        long run1 = store.createRun(projectId, "v1").getId();
        long run2 = store.createRun(projectId, "v2").getId();
        String c1, c2;
        try (GitWorkspace git = GitWorkspace.openOrInit(ws)) {
            Files.createDirectories(ws.resolve("src"));
            Files.createDirectories(ws.resolve("dist"));
            Files.writeString(ws.resolve("index.html"), "v1");
            Files.writeString(ws.resolve("src/main.js"), "// v1");
            Files.writeString(ws.resolve("dist/bundle.js"), "built"); // never shipped in the source zip
            c1 = git.commitAll("v1");
            Files.writeString(ws.resolve("index.html"), "v2");
            Files.writeString(ws.resolve("only-in-v2.js"), "x");
            c2 = git.commitAll("v2");
        }
        store.finishRun(run1, RunStatus.SUCCEEDED, null, c1);
        store.finishRun(run2, RunStatus.SUCCEEDED, null, c2);
        writeBuild(archive.dir(projectId, run1), "v1");
        writeBuild(props.previewDir().resolve(projectId), "v2");
        return new Fixture(projectId, run1, run2);
    }

    static void writeBuild(Path dir, String version) throws Exception {
        Files.createDirectories(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), version);
        Files.writeString(dir.resolve("assets/game.js"), "// " + version);
    }

    static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (!e.isDirectory()) files.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }

    static String encoded(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    MvcResult download(String projectId, long runId, String kind) throws Exception {
        return mvc.perform(get("/api/projects/" + projectId + "/runs/" + runId + "/" + kind)).andReturn();
    }

    // ---- source.zip ----

    @Test
    void sourceZipIsThatVersionsCommitTree() throws Exception {
        Fixture f = project();
        MvcResult r = download(f.projectId(), f.run1(), "source.zip");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).isEqualTo("application/zip");
        Map<String, String> files = unzip(r.getResponse().getContentAsByteArray());
        assertThat(files.keySet()).containsExactlyInAnyOrder("index.html", "src/main.js", "如何运行.txt");
        assertThat(files.get("index.html")).isEqualTo("v1");
        assertThat(files.get("如何运行.txt")).contains("npm install && npm run dev");

        String cd = r.getResponse().getHeader("Content-Disposition");
        assertThat(cd).startsWith("attachment;")
                .contains("filename*=UTF-8''" + encoded("接金币小游戏-第1版-源码.zip"))
                .containsPattern("filename=\"[\\x20-\\x7e]+\\.zip\"");
    }

    @Test
    void sourceZipOfTheLaterVersion() throws Exception {
        Fixture f = project();
        MvcResult r = download(f.projectId(), f.run2(), "source.zip");
        Map<String, String> files = unzip(r.getResponse().getContentAsByteArray());
        assertThat(files.keySet()).containsExactlyInAnyOrder("index.html", "src/main.js", "only-in-v2.js", "如何运行.txt");
        assertThat(files.get("index.html")).isEqualTo("v2");
        assertThat(r.getResponse().getHeader("Content-Disposition"))
                .contains("filename*=UTF-8''" + encoded("接金币小游戏-第2版-源码.zip"));
    }

    /** One SUCCEEDED version whose commit holds exactly {@code files}. */
    record Single(String projectId, long runId, Path workspace) {}

    Single projectWith(Map<String, String> files) throws Exception {
        String projectId = store.createProject("打砖块", "打砖块").getId();
        Path ws = props.workspaceDir().resolve(projectId);
        long runId = store.createRun(projectId, "v1").getId();
        String commit;
        try (GitWorkspace git = GitWorkspace.openOrInit(ws)) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                Path f = ws.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.writeString(f, e.getValue());
            }
            commit = git.commitAll("v1");
        }
        store.finishRun(runId, RunStatus.SUCCEEDED, null, commit);
        return new Single(projectId, runId, ws);
    }

    /** Same rule as TarSync: only the top-level node_modules/, dist/ and .git/ are left out. */
    @Test
    void sourceZipLeavesOutOnlyTopLevelBuildDirectories() throws Exception {
        Single s = projectWith(Map.of(
                "index.html", "x",
                "dist/bundle.js", "built",
                "node_modules/vite/index.js", "dep",
                "src/dist/helpers.js", "mine",
                "src/node_modules/local.js", "mine too",
                "dist.txt", "a file, not the directory"));
        MvcResult r = download(s.projectId(), s.runId(), "source.zip");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(unzip(r.getResponse().getContentAsByteArray()).keySet()).containsExactlyInAnyOrder(
                "index.html", "src/dist/helpers.js", "src/node_modules/local.js", "dist.txt", "如何运行.txt");
    }

    /** A game that ships its own 如何运行.txt must not produce a duplicate zip entry (which breaks the stream). */
    @Test
    void sourceZipWithTheGamesOwnHowToFileIsStillValid() throws Exception {
        Single s = projectWith(Map.of("index.html", "x", "如何运行.txt", "the game's own", "docs/如何运行.txt", "nested"));
        MvcResult r = download(s.projectId(), s.runId(), "source.zip");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        Map<String, String> files = unzip(r.getResponse().getContentAsByteArray());
        assertThat(files.keySet()).containsExactlyInAnyOrder("index.html", "如何运行.txt", "docs/如何运行.txt");
        assertThat(files.get("如何运行.txt")).contains("npm install && npm run dev");
        assertThat(files.get("docs/如何运行.txt")).isEqualTo("nested");
    }

    /** Checked before any byte is sent, and nothing is created on disk. */
    @Test
    void sourceZipOfAVersionWhoseWorkspaceIsGoneIs409() throws Exception {
        String projectId = store.createProject("打砖块", "打砖块").getId();
        Path ws = props.workspaceDir().resolve(projectId);
        long runId = store.createRun(projectId, "v1").getId();
        store.finishRun(runId, RunStatus.SUCCEEDED, null, "0123456789abcdef0123456789abcdef01234567");
        assertThat(ws).doesNotExist();
        mvc.perform(get("/api/projects/" + projectId + "/runs/" + runId + "/source.zip"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这一版的代码不存在了"));
        assertThat(ws).doesNotExist();
    }

    @Test
    void sourceZipOfAVersionWhoseCommitIsGoneIs409() throws Exception {
        Single s = projectWith(Map.of("index.html", "x"));
        long gone = store.createRun(s.projectId(), "v2").getId();
        store.finishRun(gone, RunStatus.SUCCEEDED, null, "0123456789abcdef0123456789abcdef01234567");
        mvc.perform(get("/api/projects/" + s.projectId() + "/runs/" + gone + "/source.zip"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这一版的代码不存在了"));
    }

    // ---- game.zip ----

    @Test
    void gameZipComesFromTheVersionArchive() throws Exception {
        Fixture f = project();
        MvcResult r = download(f.projectId(), f.run1(), "game.zip");
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).isEqualTo("application/zip");
        Map<String, String> files = unzip(r.getResponse().getContentAsByteArray());
        assertThat(files.keySet()).containsExactlyInAnyOrder("index.html", "assets/game.js", "如何运行.txt");
        assertThat(files.get("index.html")).isEqualTo("v1");
        assertThat(files.get("如何运行.txt")).contains("npx serve .").contains("file://");
        assertThat(r.getResponse().getHeader("Content-Disposition"))
                .contains("filename*=UTF-8''" + encoded("接金币小游戏-第1版-可直接玩.zip"));
    }

    @Test
    void gameZipOfTheLiveVersionFallsBackToThePreview() throws Exception {
        Fixture f = project();
        Map<String, String> files = unzip(download(f.projectId(), f.run2(), "game.zip").getResponse().getContentAsByteArray());
        assertThat(files.get("index.html")).isEqualTo("v2");
        assertThat(files).containsKey("assets/game.js");
    }

    @Test
    void gameZipOfAnOlderVersionWithoutArchiveIs409() throws Exception {
        Fixture f = project();
        archive.delete(f.projectId(), f.run1());
        mvc.perform(get("/api/projects/" + f.projectId() + "/runs/" + f.run1() + "/game.zip"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这一版没有留存构建产物，无法下载可直接玩的版本"));
    }

    // ---- refusals ----

    @Test
    void downloadsOfUnsuccessfulRunsAre409() throws Exception {
        Fixture f = project();
        long failed = store.createRun(f.projectId(), "x").getId();
        store.finishRun(failed, RunStatus.FAILED, "boom", null);
        long queued = store.createRun(f.projectId(), "never submitted").getId();
        for (long id : new long[]{failed, queued}) {
            for (String kind : new String[]{"source.zip", "game.zip"}) {
                mvc.perform(get("/api/projects/" + f.projectId() + "/runs/" + id + "/" + kind))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error").value("这一版没有生成成功，没有可下载的内容"));
            }
        }
    }

    @Test
    void unknownProjectOrRunOrRunOfAnotherProjectIs404() throws Exception {
        Fixture f = project();
        String other = store.createProject("other", "other").getId();
        for (String kind : new String[]{"source.zip", "game.zip"}) {
            mvc.perform(get("/api/projects/" + other + "/runs/" + f.run1() + "/" + kind))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.error").exists());
            mvc.perform(get("/api/projects/doesnotexist/runs/" + f.run1() + "/" + kind)).andExpect(status().isNotFound());
            mvc.perform(get("/api/projects/" + f.projectId() + "/runs/987654321/" + kind)).andExpect(status().isNotFound());
        }
    }

    // ---- publish ----

    @Test
    void publishRunsTheExportScriptAndReturnsThePushHint() throws Exception {
        Fixture f = project();
        String body = mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode j = json.readTree(body);
        assertThat(j.get("added").asBoolean()).isTrue();
        assertThat(j.get("slug").asText()).isEqualTo(f.projectId());
        assertThat(j.get("pushHint").asText())
                .isEqualTo("git add showcase/site\ngit commit -m \"showcase: add 接金币小游戏\"\ngit push");
        assertThat(j.get("siteUrl").asText()).isEqualTo("https://lpzams.github.io/playforge/");

        assertThat(runner.commands).hasSize(1);
        List<String> cmd = runner.commands.getFirst();
        assertThat(cmd).containsExactly("node-test", "showcase/export.mjs", "--api", "http://localhost:8090",
                "--add", f.projectId());
        assertThat(cmd).noneMatch(a -> a.contains("\""));
        assertThat(runner.dirs.getFirst()).isEqualTo(SCRIPT.getParent().getParent());
        assertThat(runner.timeouts.getFirst()).isEqualTo(Duration.ofMinutes(2));
    }

    /** The page disables the button while a run is going; the server refuses too. */
    @Test
    void publishWhileANewVersionIsBeingGeneratedIs409() throws Exception {
        Fixture f = project();
        long queued = store.createRun(f.projectId(), "加个最高分").getId();
        mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("正在生成新版本，完成后再加入作品展"));
        store.markRunStarted(queued, null);
        mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("正在生成新版本，完成后再加入作品展"));
        assertThat(runner.commands).isEmpty();

        store.finishRun(queued, RunStatus.FAILED, "boom", null);
        mvc.perform(post("/api/projects/" + f.projectId() + "/publish")).andExpect(status().isOk());
    }

    @Test
    void publishWithoutAPlayableVersionIs409() throws Exception {
        String projectId = store.createProject("空项目", "空项目").getId();
        mvc.perform(post("/api/projects/" + projectId + "/publish"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("这个项目还没有可玩的版本，不能加入作品展"));

        Fixture f = project();
        Files.delete(props.previewDir().resolve(f.projectId()).resolve("index.html"));
        mvc.perform(post("/api/projects/" + f.projectId() + "/publish")).andExpect(status().isConflict());
        assertThat(runner.commands).isEmpty();
    }

    @Test
    void publishWithoutTheScriptIs404() throws Exception {
        Fixture f = project();
        Files.delete(SCRIPT);
        mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(post("/api/projects/doesnotexist/publish")).andExpect(status().isNotFound());
        assertThat(runner.commands).isEmpty();
    }

    @Test
    void failingScriptIs500WithTheOutputTail() throws Exception {
        Fixture f = project();
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= 15; i++) out.add("line " + i);
        runner.next = new ShowcaseRunner.Outcome(1, out, false);
        String body = mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isInternalServerError())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode j = json.readTree(body);
        String tail = String.join("\n", out.subList(5, 15));
        assertThat(j.get("output").asText()).isEqualTo(tail);
        assertThat(j.get("error").asText()).startsWith("加入作品展失败").endsWith(tail);

        runner.next = new ShowcaseRunner.Outcome(-1, List.of("exporting..."), true);
        body = mvc.perform(post("/api/projects/" + f.projectId() + "/publish"))
                .andExpect(status().isInternalServerError())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(json.readTree(body).get("error").asText()).contains("超时").contains("exporting...");
    }
}
