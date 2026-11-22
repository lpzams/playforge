package dev.playforge.showcase;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Adds one game to showcase/site by running {@code node showcase/export.mjs --api ... --add <projectId>} from the
 * repo root. Deliberately stops there: committing and pushing the site is left to the user (see the P8-4 spec).
 */
@Service
public class ShowcasePublisher {

    static final Duration TIMEOUT = Duration.ofMinutes(2);
    private static final int TAIL_LINES = 10;

    private final ShowcaseProperties props;
    private final ShowcaseRunner runner;
    private final Environment env;

    public ShowcasePublisher(ShowcaseProperties props, ShowcaseRunner runner, Environment env) {
        this.props = props;
        this.runner = runner;
        this.env = env;
    }

    public record Published(String slug, String pushHint, String siteUrl) {}

    /** @throws NoSuchElementException the showcase is turned off or its export script is missing */
    public void checkAvailable() {
        if (!props.enabled()) throw new NoSuchElementException("作品展功能未开启");
        if (!Files.isRegularFile(props.scriptPath())) {
            throw new NoSuchElementException("找不到作品展导出脚本：" + props.scriptPath());
        }
    }

    /**
     * @throws NoSuchElementException   see {@link #checkAvailable()}
     * @throws ShowcaseFailedException  the script exited non-zero or timed out
     */
    public synchronized Published publish(String projectId, String gameName) {
        checkAvailable();
        Path script = props.scriptPath();
        Path repoRoot = script.getParent().getParent();
        String scriptArg = repoRoot.relativize(script).toString().replace('\\', '/');
        // No argument may contain a double quote: Windows re-quotes the command line and mangles them.
        List<String> cmd = List.of(props.nodeCommand(), scriptArg, "--api", "http://localhost:" + port(),
                "--add", projectId);

        ShowcaseRunner.Outcome o = runner.run(cmd, repoRoot, TIMEOUT);
        if (o.timedOut()) {
            throw new ShowcaseFailedException("加入作品展失败：导出脚本 " + TIMEOUT.toMinutes() + " 分钟内没有完成（超时）", tail(o.output()));
        }
        if (o.exitCode() != 0) {
            throw new ShowcaseFailedException("加入作品展失败（导出脚本退出码 " + o.exitCode() + "）", tail(o.output()));
        }
        String name = gameName.replace("\"", "");
        String hint = "git add showcase/site && git commit -m \"showcase: add " + name + "\" && git push";
        return new Published(projectId, hint, props.site());
    }

    /** The port this server listens on; the script reads the project through the API. */
    private String port() {
        return env.getProperty("local.server.port", env.getProperty("server.port", "8080"));
    }

    private static String tail(List<String> output) {
        List<String> lines = output.stream().filter(l -> !l.isBlank()).toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - TAIL_LINES), lines.size()));
    }
}
