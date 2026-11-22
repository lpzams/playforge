package dev.playforge.export;

import dev.playforge.config.PlayforgeProperties;
import dev.playforge.orchestration.RunRestorer;
import dev.playforge.run.PreviewArchive;
import dev.playforge.run.Project;
import dev.playforge.run.Run;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.workspace.GitWorkspace;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Downloads of one version (P8-4): its source tree, or its built game. */
@Service
public class RunExports {

    static final String NOT_SUCCEEDED = "这一版没有生成成功，没有可下载的内容";
    static final String NO_BUILD = "这一版没有留存构建产物，无法下载可直接玩的版本";
    static final String NO_SOURCE = "这一版的代码不存在了";
    static final String HOW_TO = "如何运行.txt";

    private static final Set<String> EXCLUDED_DIRS = Set.of("node_modules", "dist", ".git");

    private static final String SOURCE_README = """
            这是用 PlayForge 生成的游戏工程源码（Vite 项目）。

            运行方法（需要先安装 Node.js）：在这个目录打开终端，执行

                npm install && npm run dev

            然后在浏览器打开终端里显示的地址（通常是 http://localhost:5173）。
            打包成静态网站：npm run build，产物在 dist/ 目录。
            """;

    private static final String GAME_README = """
            这是用 PlayForge 生成并构建好的游戏，可以直接放到任何静态网站上（GitHub Pages、Netlify、自己的服务器……）。

            注意：直接双击 index.html（用 file:// 打开）会打不开——游戏用的是模块脚本，浏览器在 file:// 下会因跨域限制拒绝加载。
            请用任意静态服务器打开，例如在这个目录打开终端，执行

                npx serve .

            然后在浏览器打开终端里显示的地址。
            """;

    private final RunStore store;
    private final PreviewArchive archive;
    private final PlayforgeProperties props;

    public RunExports(RunStore store, PreviewArchive archive, PlayforgeProperties props) {
        this.store = store;
        this.archive = archive;
        this.props = props;
    }

    /** Writes a zip to the stream; called after all checks passed. */
    @FunctionalInterface
    public interface ZipBody {
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * @param fileName      the download's name, e.g. 接金币-第2版-源码.zip
     * @param asciiFileName fallback for clients that ignore {@code filename*}
     */
    public record Download(String fileName, String asciiFileName, ZipBody body) {}

    /**
     * @throws NoSuchElementException  unknown project or run, or the run belongs to another project
     * @throws ExportRefusedException  the run did not succeed, or its workspace or commit is gone
     */
    public Download source(String projectId, long runId) {
        Located v = locate(projectId, runId);
        Path ws = props.workspaceDir().resolve(projectId);
        String commit = v.run().getResultCommit();
        // Checked before anything is streamed: once the headers are out, a failure can only cut the zip short.
        try (GitWorkspace git = GitWorkspace.openExisting(ws).orElseThrow(() -> new ExportRefusedException(NO_SOURCE))) {
            if (!git.hasCommit(commit)) throw new ExportRefusedException(NO_SOURCE);
        }
        return new Download(v.name() + "-第" + v.number() + "版-源码.zip",
                "playforge-" + projectId + "-v" + v.number() + "-source.zip", out -> {
            try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8);
                 GitWorkspace git = GitWorkspace.openExisting(ws).orElseThrow(() -> new IOException("workspace gone: " + ws))) {
                git.forEachFile(commit, (path, content) -> {
                    // the game's own 如何运行.txt would be a duplicate entry, which breaks the zip: ours replaces it
                    if (!excluded(path) && !path.equals(HOW_TO)) put(zip, path, content);
                });
                putText(zip, HOW_TO, SOURCE_README);
            }
        });
    }

    /**
     * The version's archived build; the live version falls back to the preview directory.
     * @throws NoSuchElementException  unknown project or run, or the run belongs to another project
     * @throws ExportRefusedException  the run did not succeed, or its build is gone
     */
    public Download game(String projectId, long runId) {
        Located v = locate(projectId, runId);
        Path dir;
        if (archive.exists(projectId, runId)) dir = archive.dir(projectId, runId);
        else if (v.live() && Files.isRegularFile(livePreview(projectId).resolve("index.html"))) dir = livePreview(projectId);
        else throw new ExportRefusedException(NO_BUILD);
        return new Download(v.name() + "-第" + v.number() + "版-可直接玩.zip",
                "playforge-" + projectId + "-v" + v.number() + "-game.zip", out -> {
            try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
                List<Path> files;
                try (Stream<Path> walk = Files.walk(dir)) {
                    files = walk.filter(Files::isRegularFile).sorted().toList();
                }
                for (Path f : files) {
                    String path = dir.relativize(f).toString().replace('\\', '/');
                    if (path.equals(HOW_TO)) continue;
                    try (InputStream in = Files.newInputStream(f)) {
                        put(zip, path, in);
                    }
                }
                putText(zip, HOW_TO, GAME_README);
            }
        });
    }

    /** Whether the project has a version that can be played now: a live run whose build is in the preview. */
    public boolean playable(String projectId) {
        return RunRestorer.liveRunId(store.listRuns(projectId)) != null
                && Files.isRegularFile(livePreview(projectId).resolve("index.html"));
    }

    /** The game's name as the web shows it (see web/src/pages/ProjectPage.vue). */
    public static String gameName(String title) {
        String t = title == null ? "" : title;
        int cut = indexOfAny(t, '：', ':');
        String name = (cut < 0 ? t : t.substring(0, cut));
        if (name.startsWith("一个")) name = name.substring(2);
        return name;
    }

    public String gameName(Project p) {
        String name = gameName(p.getTitle()).strip();
        return name.isEmpty() ? "游戏" : name;
    }

    private record Located(Run run, int number, boolean live, String name) {}

    private Located locate(String projectId, long runId) {
        Project project = store.getProject(projectId);
        List<Run> runs = store.listRuns(projectId);
        int index = -1;
        for (int i = 0; i < runs.size(); i++) if (runs.get(i).getId() == runId) index = i;
        if (index < 0) throw new NoSuchElementException("run " + runId + " not found in project " + projectId);
        Run run = runs.get(index);
        if (run.getStatus() != RunStatus.SUCCEEDED || run.getResultCommit() == null) {
            throw new ExportRefusedException(NOT_SUCCEEDED);
        }
        boolean live = run.getId().equals(RunRestorer.liveRunId(runs));
        return new Located(run, index + 1, live, safeFileName(gameName(project)));
    }

    private Path livePreview(String projectId) {
        return props.previewDir().resolve(projectId);
    }

    /** Same rule as TarSync: only the top-level node_modules/, dist/ and .git/ directories are left out. */
    static boolean excluded(String path) {
        int slash = path.indexOf('/');
        return slash > 0 && EXCLUDED_DIRS.contains(path.substring(0, slash));
    }

    private static void put(ZipOutputStream zip, String path, InputStream content) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        content.transferTo(zip);
        zip.closeEntry();
    }

    private static void putText(ZipOutputStream zip, String path, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /** Characters Windows forbids in file names would make browsers rename the download. */
    private static String safeFileName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
    }

    private static int indexOfAny(String s, char a, char b) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == a || s.charAt(i) == b) return i;
        return -1;
    }
}
