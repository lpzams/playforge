package dev.playforge.showcase;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

/**
 * Adding a game to the showcase (P8-4).
 *
 * @param enabled default true; without the script (no showcase directory in the repo) it counts as off anyway
 * @param script  showcase/export.mjs; relative paths resolve against the backend's working directory. The repo
 *                root (the script's working directory) is the parent of the script's directory.
 * @param node    the node executable
 * @param siteUrl where the published showcase lives
 */
@ConfigurationProperties("playforge.showcase")
public record ShowcaseProperties(Boolean enabled, String script, String node, String siteUrl) {

    static final String DEFAULT_SCRIPT = "../showcase/export.mjs";
    static final String DEFAULT_SITE = "https://lpzams.github.io/playforge/";

    @Override
    public Boolean enabled() {
        return enabled == null || enabled;
    }

    public Path scriptPath() {
        return Path.of(blank(script) ? DEFAULT_SCRIPT : script.trim()).toAbsolutePath().normalize();
    }

    public String nodeCommand() {
        return blank(node) ? "node" : node.trim();
    }

    public String site() {
        return blank(siteUrl) ? DEFAULT_SITE : siteUrl.trim();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
