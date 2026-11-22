package dev.playforge.api;

import dev.playforge.export.ExportRefusedException;
import dev.playforge.export.RunExports;
import dev.playforge.run.Project;
import dev.playforge.run.RunStatus;
import dev.playforge.run.RunStore;
import dev.playforge.showcase.ShowcasePublisher;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** P8-4: download a version, add a game to the showcase. */
@RestController
@RequestMapping("/api/projects/{projectId}")
public class ExportController {

    static final String NOT_PLAYABLE = "这个项目还没有可玩的版本，不能加入作品展";
    static final String BUSY = "正在生成新版本，完成后再加入作品展";

    private final RunExports exports;
    private final ShowcasePublisher showcase;
    private final RunStore store;

    public ExportController(RunExports exports, ShowcasePublisher showcase, RunStore store) {
        this.exports = exports;
        this.showcase = showcase;
        this.store = store;
    }

    /** The version's source tree (its result commit) as a zip. */
    @GetMapping("/runs/{runId}/source.zip")
    public void source(@PathVariable String projectId, @PathVariable long runId, HttpServletResponse response)
            throws IOException {
        send(refusalsAsConflict(() -> exports.source(projectId, runId)), response);
    }

    /** The version's built game as a zip, deployable to any static host. */
    @GetMapping("/runs/{runId}/game.zip")
    public void game(@PathVariable String projectId, @PathVariable long runId, HttpServletResponse response)
            throws IOException {
        send(refusalsAsConflict(() -> exports.game(projectId, runId)), response);
    }

    /** Exports the game into showcase/site; committing and pushing it is left to the user. */
    @PostMapping("/publish")
    public Map<String, Object> publish(@PathVariable String projectId) {
        Project project = store.getProject(projectId);
        showcase.checkAvailable();
        boolean busy = store.listRuns(projectId).stream()
                .anyMatch(r -> r.getStatus() == RunStatus.QUEUED || r.getStatus() == RunStatus.RUNNING);
        if (busy) throw new ConflictException(BUSY);
        if (!exports.playable(projectId)) throw new ConflictException(NOT_PLAYABLE);
        ShowcasePublisher.Published p = showcase.publish(projectId, exports.gameName(project));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("added", true);
        body.put("slug", p.slug());
        body.put("pushHint", p.pushHint());
        body.put("siteUrl", p.siteUrl());
        return body;
    }

    private static RunExports.Download refusalsAsConflict(java.util.function.Supplier<RunExports.Download> d) {
        try {
            return d.get();
        } catch (ExportRefusedException e) {
            throw new ConflictException(e.getMessage());
        }
    }

    private static void send(RunExports.Download d, HttpServletResponse response) throws IOException {
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(d.fileName(), d.asciiFileName()));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        d.body().writeTo(response.getOutputStream());
        response.flushBuffer();
    }

    /** RFC 6266 / 5987: an ASCII {@code filename} fallback plus the UTF-8 {@code filename*}. */
    static String contentDisposition(String fileName, String asciiFallback) {
        String ascii = asciiFallback.replaceAll("[^\\x20-\\x7e]|[\"\\\\]", "_");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + rfc5987(fileName);
    }

    private static String rfc5987(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "!#$&+-.^_`|~".indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }
}
