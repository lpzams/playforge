package dev.playforge.api;

import dev.playforge.config.PlayforgeProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves a project's last playtested build from {@code previews/<projectId>/}. Every request path is decoded,
 * resolved and checked to stay inside that directory; anything else is a plain 404.
 */
@RestController
public class PreviewController {

    private static final Pattern PROJECT_ID = Pattern.compile("[a-z0-9]{12}");
    /** Must match the header the playtest harness (sandbox/playtest/run.mjs) serves games with. */
    static final String PREVIEW_CSP = "sandbox allow-scripts allow-pointer-lock";

    private final PlayforgeProperties props;

    public PreviewController(PlayforgeProperties props) {
        this.props = props;
    }

    /** Without the trailing slash the game's relative asset URLs would resolve against /preview/. */
    @GetMapping("/preview/{projectId}")
    public ResponseEntity<Void> redirect(@PathVariable String projectId) {
        if (!PROJECT_ID.matcher(projectId).matches()) return ResponseEntity.notFound().build();
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("/preview/" + projectId + "/")).build();
    }

    @GetMapping("/preview/{projectId}/**")
    public ResponseEntity<Resource> file(@PathVariable String projectId, HttpServletRequest request) {
        if (!PROJECT_ID.matcher(projectId).matches()) return ResponseEntity.notFound().build();

        String prefix = request.getContextPath() + "/preview/" + projectId + "/";
        String uri = request.getRequestURI();
        if (!uri.startsWith(prefix)) return ResponseEntity.notFound().build();
        String rel = URLDecoder.decode(uri.substring(prefix.length()).replace("+", "%2B"), StandardCharsets.UTF_8);
        if (rel.isEmpty() || rel.endsWith("/")) rel += "index.html";

        Path root = props.previewDir().resolve(projectId).normalize();
        Path file;
        try {
            file = root.resolve(rel).normalize();
        } catch (InvalidPathException e) {
            return ResponseEntity.notFound().build();
        }
        if (!file.startsWith(root) || !Files.isRegularFile(file)) return ResponseEntity.notFound().build();

        MediaType type = MediaTypeFactory.getMediaType(file.getFileName().toString())
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
        Resource body = new FileSystemResource(file);
        if (rel.equals("index.html")) {
            try {
                body = new ByteArrayResource(withHiDpiShim(Files.readString(file, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                return ResponseEntity.notFound().build();
            }
        }
        return ResponseEntity.ok()
                .contentType(type)
                .cacheControl(CacheControl.noStore())
                // Generated games are untrusted code: give them an opaque origin so they can't call /api/**
                // with the API's origin. Module scripts are fetched with CORS from that opaque origin, hence ACAO *.
                .header("Content-Security-Policy", PREVIEW_CSP)
                .header("Access-Control-Allow-Origin", "*")
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }

    /**
     * Served by the web UI (web/public): the hi-DPI shim and the capture bridge (answers the platform's
     * "circle to edit" snapshot request). Classic scripts, so the opaque origin needs no CORS for them.
     */
    /**
     * Changes on every backend start. The two scripts are served without a version in their name, so a browser kept
     * an older hidpi.js (one that broke WebGL games) even after the fix shipped; a new query string per start makes
     * it load the current files.
     */
    static final String SHIM_VERSION = Long.toString(System.currentTimeMillis(), 36);
    static final String HI_DPI_SHIM = "<script defer src=\"/hidpi.js?v=" + SHIM_VERSION + "\"></script>"
            + "<script defer src=\"/bridge.js?v=" + SHIM_VERSION + "\"></script>";
    private static final Pattern MODULE_SCRIPT = Pattern.compile("<script[^>]*type=[\"']module[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEAD_END = Pattern.compile("</head>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOCTYPE = Pattern.compile("^\\s*<!doctype[^>]*>", Pattern.CASE_INSENSITIVE);

    /**
     * Loads the hi-DPI shim before the game: generated games draw on a small fixed canvas, and the shim sizes it to the
     * frame and renders it at full resolution (same file as the showcase's). Deferred scripts run in document order,
     * so placed before the module it runs first. The playtest harness serves builds itself and never sees this.
     */
    static String withHiDpiShim(String html) {
        Matcher m = MODULE_SCRIPT.matcher(html);
        if (m.find()) return html.substring(0, m.start()) + HI_DPI_SHIM + "\n    " + html.substring(m.start());
        m = HEAD_END.matcher(html);
        if (m.find()) return html.substring(0, m.start()) + HI_DPI_SHIM + html.substring(m.start());
        m = DOCTYPE.matcher(html);
        if (m.find()) return html.substring(0, m.end()) + HI_DPI_SHIM + html.substring(m.end());
        return HI_DPI_SHIM + html;
    }
}
