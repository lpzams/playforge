package dev.playforge.setup;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.process.ExecResult;
import dev.playforge.process.ProcessRunner;
import dev.playforge.showcase.ShowcaseProperties;
import dev.playforge.sandbox.docker.DockerOps;
import dev.playforge.sandbox.docker.DockerRunSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class SetupCheckerTest {

    static final String TOKEN = "sk-ant-oat01-very-secret-value";

    /** Docker double: every answer is configurable, nothing touches a real daemon. */
    static class FakeDocker implements DockerOps {
        volatile String version = "29.1.3";
        volatile boolean image = true;
        volatile boolean gateway = true;
        volatile Duration imageDelay = Duration.ZERO;
        volatile RuntimeException gatewayError;
        /** What the reachability probe in the gateway prints, per host: an HTTP status or "ERR <code>". */
        final Map<String, String> reach = new java.util.concurrent.ConcurrentHashMap<>(Map.of("api.anthropic.com", "200 US", "chatgpt.com", "200 CA"));
        final List<List<String>> execs = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile Duration execDelay = Duration.ZERO;
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public boolean available() { return version != null; }
        @Override public String serverVersion() { calls.add("version"); return version; }
        @Override public boolean imageExists(String img) {
            calls.add("image " + img);
            if (!imageDelay.isZero()) {
                try { Thread.sleep(imageDelay.toMillis()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return image;
        }
        @Override public List<String> findRunning(Map<String, String> labels) {
            calls.add("findRunning " + labels);
            if (gatewayError != null) throw gatewayError;
            return gateway ? List.of("g1") : List.of();
        }
        @Override public String runDetached(DockerRunSpec spec) { throw new UnsupportedOperationException(); }
        @Override public ExecResult exec(String id, List<String> cmd, byte[] stdin, Duration t, CancellationToken c, Consumer<String> out) {
            execs.add(cmd);
            if (!execDelay.isZero()) {
                try { Thread.sleep(execDelay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            String script = String.join(" ", cmd);
            reach.forEach((host, answer) -> { if (script.contains("h='" + host + "'")) out.accept(answer); });
            return new ExecResult(0, "");
        }
        @Override public void copyIn(String id, Path hostDir) { throw new UnsupportedOperationException(); }
        @Override public void copyOut(String id, Path hostDir) { throw new UnsupportedOperationException(); }
        @Override public void copyDirOut(String id, String rel, Path hostDir) { throw new UnsupportedOperationException(); }
        @Override public void remove(String id) { throw new UnsupportedOperationException(); }
        @Override public void removeNamed(String name) { throw new UnsupportedOperationException(); }
        @Override public boolean healthy(String id) { throw new UnsupportedOperationException(); }
        @Override public int removeLabeled(Map<String, String> labels) { throw new UnsupportedOperationException(); }
        @Override public void ensureNetwork(String name, boolean internal) { throw new UnsupportedOperationException(); }
        @Override public void connect(String network, String id) { throw new UnsupportedOperationException(); }
        @Override public String containerIp(String id, String network) { throw new UnsupportedOperationException(); }
    }

    @TempDir Path tmp;
    Path workspace;
    Path web;
    Path codexAuth;
    final Map<String, String> env = new HashMap<>();
    final FakeDocker docker = new FakeDocker();

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(tmp.resolve("workspaces"));
        web = Files.createDirectories(tmp.resolve("web-dist"));
        Files.writeString(web.resolve("index.html"), "<html></html>");
        codexAuth = tmp.resolve("auth.json");
        Files.writeString(codexAuth, "{}");
        env.put("PLAYFORGE_CLAUDE_TOKEN", TOKEN);
    }

    PlayforgeProperties props(String provider, String coder, String reviewer, boolean egress) {
        var sandbox = new PlayforgeProperties.SandboxConfig(provider, "playforge-sandbox:p4", 2, Duration.ofSeconds(60),
                codexAuth.toString(), "docker",
                new PlayforgeProperties.Egress(egress, "", List.of("api.anthropic.com"), "egress.mjs"), null);
        return new PlayforgeProperties(workspace.toString(), null,
                new PlayforgeProperties.Engines(coder, reviewer, null, null), sandbox, tmp.resolve("previews").toString(),
                web.toString(), null);
    }

    SetupChecker checker(PlayforgeProperties props) {
        return new SetupChecker(props, env::get, docker, Duration.ofMillis(500));
    }

    SetupChecker real() {
        return checker(props("docker", "claude", "codex", true));
    }

    static List<String> ids(SetupReport r) {
        return r.checks().stream().map(SetupReport.Check::id).toList();
    }

    static SetupReport.Check find(SetupReport r, String id) {
        return r.checks().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void allOkIsReady() {
        SetupReport r = real().check();

        assertThat(ids(r)).containsExactly("docker", "image", "gateway", "claude-api", "codex-api", "claude", "codex", "workspace", "web");
        assertThat(r.checks()).allSatisfy(c -> {
            assertThat(c.ok()).as(c.id() + ": " + c.detail()).isTrue();
            assertThat(c.fix()).isNull();
            assertThat(c.label()).isNotBlank();
            assertThat(c.detail()).isNotBlank();
        });
        assertThat(r.ready()).isTrue();
        assertThat(find(r, "docker").detail()).contains("29.1.3");
        assertThat(docker.calls).contains("image playforge-sandbox:p4", "findRunning {playforge.egress=app}");
    }

    @Test
    void missingImageIsNotReadyAndSaysHowToBuildIt() {
        docker.image = false;

        SetupReport r = real().check();

        assertThat(r.ready()).isFalse();
        SetupReport.Check image = find(r, "image");
        assertThat(image.ok()).isFalse();
        assertThat(image.detail()).contains("playforge-sandbox:p4");
        assertThat(image.fix()).contains("docker build").contains("-t playforge-sandbox:p4 sandbox");
        assertThat(find(r, "docker").ok()).isTrue();
    }

    @Test
    void dockerDownFailsDockerChecksWithoutAskingTheDaemonAgain() {
        docker.version = null;

        SetupReport r = real().check();

        assertThat(r.ready()).isFalse();
        assertThat(find(r, "docker").ok()).isFalse();
        assertThat(find(r, "docker").fix()).contains("Docker Desktop");
        assertThat(find(r, "image").ok()).isFalse();
        assertThat(find(r, "gateway").ok()).isFalse();
        assertThat(docker.calls).containsExactly("version");
        assertThat(find(r, "workspace").ok()).isTrue();
    }

    @Test
    void missingTokenAndCodexCredentials() throws Exception {
        env.remove("PLAYFORGE_CLAUDE_TOKEN");
        Files.delete(codexAuth);

        SetupReport r = real().check();

        assertThat(find(r, "claude").ok()).isFalse();
        assertThat(find(r, "claude").fix()).contains("claude setup-token").contains("PLAYFORGE_CLAUDE_TOKEN");
        assertThat(find(r, "codex").ok()).isFalse();
        assertThat(find(r, "codex").fix()).contains("codex login");
        assertThat(r.ready()).isFalse();
    }

    @Test
    void blankTokenCountsAsMissing() {
        env.put("PLAYFORGE_CLAUDE_TOKEN", "   ");

        assertThat(find(real().check(), "claude").ok()).isFalse();
    }

    @Test
    void tokenValueNeverAppearsInTheJson() throws Exception {
        String json = new ObjectMapper().writeValueAsString(real().check());

        assertThat(json).doesNotContain(TOKEN).doesNotContain("very-secret").contains("\"claude\"");
    }

    @Test
    void localProviderOmitsDockerChecks() {
        SetupReport r = checker(props("local", "claude", "codex", true)).check();

        assertThat(ids(r)).containsExactly("claude", "codex", "workspace", "web");
        assertThat(docker.calls).isEmpty();
    }

    @Test
    void demoEnginesOmitClaudeAndCodex() {
        SetupReport r = checker(props("local", "demo", "demo", true)).check();

        assertThat(ids(r)).containsExactly("workspace", "web");
        assertThat(r.ready()).isTrue();
    }

    @Test
    void egressDisabledOmitsGateway() {
        SetupReport r = checker(props("docker", "claude", "codex", false)).check();

        assertThat(ids(r)).containsExactly("docker", "image", "claude", "codex", "workspace", "web");
    }

    @Test
    void claudeAsPlayerOnlyStillNeedsTheToken() {
        var p = props("local", "demo", "demo", true);
        var withPlayer = new PlayforgeProperties(p.workspaceRoot(), null,
                new PlayforgeProperties.Engines("demo", "demo", "claude", null), p.sandbox(), p.previewRoot(),
                p.webRoot(), null);

        assertThat(ids(checker(withPlayer).check())).containsExactly("claude", "workspace", "web");
    }

    @Test
    void aThrowingCheckFailsOnlyThatCheck() {
        docker.gatewayError = new IllegalStateException("boom");

        SetupReport r = real().check();

        SetupReport.Check gw = find(r, "gateway");
        assertThat(gw.ok()).isFalse();
        assertThat(gw.detail()).contains("boom");
        assertThat(gw.fix()).isNotBlank();
        // Reachability is probed from the gateway, so it can't be checked either; everything else is unaffected.
        assertThat(r.checks()).filteredOn(c -> !List.of("gateway", "claude-api", "codex-api").contains(c.id()))
                .allMatch(SetupReport.Check::ok);
    }

    @Test
    void aHangingCheckTimesOut() {
        docker.imageDelay = Duration.ofSeconds(10);

        long start = System.nanoTime();
        SetupReport r = real().check();
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(ms).isLessThan(3000);
        SetupReport.Check image = find(r, "image");
        assertThat(image.ok()).isFalse();
        assertThat(image.detail()).contains("检查超时");
        assertThat(find(r, "gateway").ok()).isTrue();
    }

    @Test
    void missingWebBuild() throws Exception {
        Files.delete(web.resolve("index.html"));

        SetupReport.Check w = find(real().check(), "web");
        assertThat(w.ok()).isFalse();
        assertThat(w.fix()).contains("npm run build");
    }

    @Test
    void unwritableWorkspace() throws Exception {
        Path file = Files.writeString(tmp.resolve("not-a-dir"), "x");
        var p = props("local", "demo", "demo", true);
        var bad = new PlayforgeProperties(file.toString(), null, p.engines(), p.sandbox(), p.previewRoot(), p.webRoot(), null);

        SetupReport.Check w = find(checker(bad).check(), "workspace");
        assertThat(w.ok()).isFalse();
        assertThat(w.detail()).contains(file.toString());
    }

    @Test
    void aReachableServiceReportsTheExitRegionItSees() {
        SetupReport r = real().check();
        assertThat(find(r, "codex-api").ok()).isTrue();
        assertThat(find(r, "codex-api").detail()).contains("chatgpt.com").contains("CA");
        assertThat(find(r, "claude-api").detail()).contains("api.anthropic.com").contains("US");
    }

    @Test
    void probesTheCredentialFreeDiagnosticsPageNotAnApiEndpoint() {
        // An API endpoint answers credential-less requests with errors (chatgpt.com said 451 "no_biscuit_no_service"),
        // which once read as "region refused" while the service was reachable. /cdn-cgi/trace needs no credentials.
        real().check();
        assertThat(docker.execs).allSatisfy(cmd -> assertThat(String.join(" ", cmd)).contains("/cdn-cgi/trace"));
    }

    @Test
    void aServiceAnsweringWithAnErrorStatusIsNotReady() {
        docker.reach.put("chatgpt.com", "403 -");
        SetupReport r = real().check();
        SetupReport.Check codex = find(r, "codex-api");
        assertThat(codex.ok()).isFalse();
        assertThat(codex.detail()).contains("chatgpt.com").contains("403");
        assertThat(r.ready()).isFalse();
    }

    @Test
    void anUnreachableServiceIsNotReady() {
        docker.reach.put("api.anthropic.com", "ERR ECONNRESET");
        SetupReport.Check claude = find(real().check(), "claude-api");
        assertThat(claude.ok()).isFalse();
        assertThat(claude.detail()).contains("ECONNRESET");
    }

    @Test
    void reachabilityIsProbedFromTheGatewayWithoutQuotesOrCredentials() {
        real().check();
        assertThat(docker.execs).hasSize(2).allSatisfy(cmd -> {
            assertThat(cmd).noneMatch(a -> a.contains("\""));
            assertThat(String.join(" ", cmd)).doesNotContain(TOKEN);
            // the probe gives up inside the check's deadline (which also covers starting docker exec), so a hung
            // connection reports the real reason instead of a timeout
            assertThat(String.join(" ", cmd)).contains("setTimeout(()=>fail('Timeout')," + SetupChecker.REACH_PROBE_MILLIS + ")");
        });
    }

    @Test
    void reachabilityGoesThroughTheGatewaysOwnProxyLikeTheSandboxes() {
        // Fetching straight from the gateway container skipped a configured upstream proxy: with the host online only
        // through a proxy, Codex read as unreachable while generation worked.
        real().check();
        assertThat(docker.execs).allSatisfy(cmd -> {
            String script = String.join(" ", cmd);
            assertThat(script).contains("net.connect(3128,'127.0.0.1'").contains("'CONNECT '+h+':443");
            assertThat(script).doesNotContain("fetch(");
        });
    }

    @Test
    void theReachScriptRunsInNode() throws Exception {
        // The probe is a JavaScript string built in Java: make sure it at least parses (node --check reads stdin).
        String script = SetupChecker.reachScript("chatgpt.com");
        org.junit.jupiter.api.Assumptions.assumeTrue(nodeAvailable(), "node is not on PATH");
        Process p = new ProcessBuilder("node", "--check").redirectErrorStream(true).start();
        p.getOutputStream().write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
    }

    static boolean nodeAvailable() {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void aSlowReachabilityProbeGetsMoreTimeThanTheOtherChecks() {
        // A model service reached through a proxy took about 5 s; the 5 s deadline of the other checks reported a
        // timeout while it was reachable.
        docker.execDelay = Duration.ofMillis(1500);
        SetupReport r = real().check(); // the other checks get 500 ms here
        assertThat(find(r, "workspace").ok()).isTrue();
        assertThat(find(r, "codex-api").ok()).as(find(r, "codex-api").detail()).isTrue();
    }

    // ---- cached report ----

    long countVersionCalls() {
        return docker.calls.stream().filter("version"::equals).count();
    }

    @Test
    void theReportIsCachedForThirtySeconds() {
        long[] now = {0};
        SetupChecker checker = real();
        checker.clock = () -> now[0];

        SetupReport first = checker.report(false);
        now[0] += Duration.ofSeconds(29).toNanos();
        assertThat(checker.report(false)).isSameAs(first);
        assertThat(countVersionCalls()).isEqualTo(1);

        now[0] += Duration.ofSeconds(2).toNanos();
        assertThat(checker.report(false)).isNotSameAs(first);
        assertThat(countVersionCalls()).isEqualTo(2);
    }

    @Test
    void aFreshReportBypassesTheCacheAndRefreshesIt() {
        long[] now = {0};
        SetupChecker checker = real();
        checker.clock = () -> now[0];

        SetupReport first = checker.report(false);
        docker.image = false;
        SetupReport fresh = checker.report(true);

        assertThat(fresh.ready()).isFalse();
        assertThat(countVersionCalls()).isEqualTo(2);
        docker.image = true;
        SetupReport ok = checker.report(true);
        assertThat(checker.report(false)).isSameAs(ok).isNotSameAs(first);
    }

    @Test
    void aFailingReportIsNotCached() {
        // Right after startup Docker is busy creating the gateway and the pool, so a check can time out once.
        // Caching that failure would show "还有 N 项没准备好" on the home page for 30 s although all is fine.
        long[] now = {0};
        SetupChecker checker = real();
        checker.clock = () -> now[0];
        docker.version = null;

        assertThat(checker.report(false).ready()).isFalse();
        docker.version = "29.1.3";
        assertThat(checker.report(false).ready()).isTrue();
        assertThat(countVersionCalls()).isEqualTo(2);
    }

    @Test
    void withoutAGatewayReachabilityIsNotChecked() {
        docker.gateway = false;
        SetupReport r = real().check();
        assertThat(find(r, "codex-api").ok()).isFalse();
        assertThat(find(r, "codex-api").detail()).contains("网关");
        assertThat(docker.execs).isEmpty();
    }

    @Test
    void reachabilityIsOnlyCheckedForEnginesInUse() {
        var p = props("docker", "claude", "demo", true);
        assertThat(ids(checker(p).check())).contains("claude-api").doesNotContain("codex-api");
    }

    // ---- node (for adding a game to the showcase) ----

    final List<String> nodeCalls = new java.util.concurrent.CopyOnWriteArrayList<>();

    ShowcaseProperties showcase(boolean enabled) throws Exception {
        Path script = Files.createDirectories(tmp.resolve("repo/showcase")).resolve("export.mjs");
        Files.writeString(script, "// export");
        return new ShowcaseProperties(enabled, script.toString(), "C:/tools/node/node.exe", null);
    }

    SetupChecker withShowcase(ShowcaseProperties showcase, String nodeVersion) {
        return new SetupChecker(props("docker", "claude", "codex", true), env::get, docker, Duration.ofMillis(500),
                showcase, node -> {
                    nodeCalls.add(node);
                    return nodeVersion;
                });
    }

    @Test
    void nodeIsCheckedLastWhenTheShowcaseIsAvailable() throws Exception {
        SetupReport r = withShowcase(showcase(true), "v22.11.0").check();

        assertThat(ids(r)).containsExactly("docker", "image", "gateway", "claude-api", "codex-api", "claude", "codex",
                "workspace", "web", "node");
        SetupReport.Check node = find(r, "node");
        assertThat(node.ok()).isTrue();
        assertThat(node.label()).isNotBlank();
        assertThat(node.detail()).contains("v22.11.0");
        assertThat(node.fix()).isNull();
        assertThat(r.ready()).isTrue();
        assertThat(nodeCalls).containsExactly("C:/tools/node/node.exe");
    }

    @Test
    void nodeThatDoesNotRunIsNotReadyAndSaysHowToFixIt() throws Exception {
        SetupReport r = withShowcase(showcase(true), null).check();

        SetupReport.Check node = find(r, "node");
        assertThat(node.ok()).isFalse();
        assertThat(node.detail()).contains("C:/tools/node/node.exe");
        assertThat(node.fix()).isEqualTo(
                "安装 Node.js 20+ 并确保后端进程的 PATH 里有 node，或在配置 playforge.showcase.node 指定 node 的完整路径");
        assertThat(r.ready()).isFalse();
    }

    @Test
    void nodeIsNotCheckedWhenTheShowcaseIsOff() throws Exception {
        SetupReport r = withShowcase(showcase(false), null).check();
        assertThat(ids(r)).doesNotContain("node");
        assertThat(nodeCalls).isEmpty();
    }

    @Test
    void nodeIsNotCheckedWithoutTheExportScript() {
        ShowcaseProperties noScript = new ShowcaseProperties(true, tmp.resolve("nope/export.mjs").toString(), null, null);
        SetupReport r = withShowcase(noScript, null).check();
        assertThat(ids(r)).doesNotContain("node");
        assertThat(nodeCalls).isEmpty();
    }

    @Test
    void realNodeProbeRunsVersionWithAShortTimeoutAndNoQuotes() {
        List<List<String>> cmds = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Duration> timeouts = new java.util.concurrent.CopyOnWriteArrayList<>();
        int[] exit = {0};
        ProcessRunner fake = new ProcessRunner() {
            @Override
            public ExecResult run(List<String> cmd, Map<String, String> extraEnv, byte[] stdin, Duration timeout,
                                  CancellationToken cancel, Consumer<String> out) {
                cmds.add(cmd);
                timeouts.add(timeout);
                out.accept("v20.18.1");
                return new ExecResult(exit[0], "");
            }
        };
        var probe = SetupChecker.nodeVersion(fake);

        assertThat(probe.apply("node")).isEqualTo("v20.18.1");
        assertThat(cmds).containsExactly(List.of("node", "--version"));
        assertThat(cmds.get(0)).noneMatch(a -> a.contains("\""));
        assertThat(timeouts.get(0)).isLessThanOrEqualTo(Duration.ofSeconds(5));
        exit[0] = 1;
        assertThat(probe.apply("node")).isNull();
    }

    @Test
    void realNodeProbeTreatsAMissingExecutableAsNotRunning() {
        ProcessRunner fake = new ProcessRunner() {
            @Override
            public ExecResult run(List<String> cmd, Map<String, String> extraEnv, byte[] stdin, Duration timeout,
                                  CancellationToken cancel, Consumer<String> out) {
                throw new java.io.UncheckedIOException("cannot start " + cmd.get(0), new java.io.IOException("not found"));
            }
        };
        assertThat(SetupChecker.nodeVersion(fake).apply("node")).isNull();
    }
}
