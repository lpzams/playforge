package dev.playforge.setup;

import dev.playforge.common.CancellationToken;
import dev.playforge.config.PlayforgeProperties;
import dev.playforge.process.ExecResult;
import dev.playforge.process.ProcessRunner;
import dev.playforge.process.ProcessTimeoutException;
import dev.playforge.sandbox.docker.CliDockerOps;
import dev.playforge.sandbox.docker.DockerOps;
import dev.playforge.sandbox.docker.EgressGateway;
import dev.playforge.showcase.ShowcaseProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Checks the prerequisites of the current configuration (Docker, sandbox image, egress gateway, Claude token,
 * Codex credentials, workspace, web build, node for the showcase). Only applicable checks are reported; each runs on its own virtual
 * thread with a time limit, and a check that throws or hangs only fails itself. Never reveals the token's value.
 */
@Service
public class SetupChecker {

    static final String TOKEN_ENV = "PLAYFORGE_CLAUDE_TOKEN";

    private final PlayforgeProperties props;
    private final Function<String, String> env;
    private final DockerOps docker;
    private final Duration timeout;
    private final ShowcaseProperties showcase;
    private final Function<String, String> nodeVersion;

    @Autowired
    public SetupChecker(PlayforgeProperties props, ProcessRunner runner, ShowcaseProperties showcase) {
        this(props, System::getenv, new CliDockerOps(runner, props.sandbox().dockerCommand(), System::getenv),
                Duration.ofSeconds(5), showcase, nodeVersion(runner));
    }

    /**
     * @param env     host environment lookup (normally {@code System::getenv})
     * @param timeout limit of each check
     */
    public SetupChecker(PlayforgeProperties props, Function<String, String> env, DockerOps docker, Duration timeout) {
        this(props, env, docker, timeout, null, node -> null);
    }

    /**
     * @param showcase    the showcase settings (null = no node check)
     * @param nodeVersion runs {@code <node> --version}: its output, or null when it can't be started or exits non-zero
     */
    public SetupChecker(PlayforgeProperties props, Function<String, String> env, DockerOps docker, Duration timeout,
                        ShowcaseProperties showcase, Function<String, String> nodeVersion) {
        this.props = props;
        this.env = env;
        this.docker = docker;
        this.timeout = timeout;
        this.showcase = showcase;
        this.nodeVersion = nodeVersion;
    }

    /** The real {@code <node> --version}, through {@code runner} with a short timeout. */
    public static Function<String, String> nodeVersion(ProcessRunner runner) {
        return node -> {
            List<String> out = new ArrayList<>();
            try {
                ExecResult r = runner.run(List.of(node, "--version"), Map.of(), null, Duration.ofSeconds(4),
                        new CancellationToken(), out::add);
                if (r.exitCode() != 0) return null;
            } catch (UncheckedIOException | ProcessTimeoutException e) {
                return null;
            }
            return out.stream().map(String::trim).filter(l -> !l.isEmpty()).findFirst().orElse("");
        };
    }

    private record Outcome(boolean ok, String detail) {}

    private record Spec(String id, String label, String fix, Callable<Outcome> body) {}

    private record Pending(Spec spec, Future<Outcome> future, long deadlineNanos, Duration limit) {}

    static final Duration CACHE_FOR = Duration.ofSeconds(30);

    /** Nanosecond clock for the cache (a test seam). */
    volatile LongSupplier clock = System::nanoTime;
    private SetupReport cached;
    private long cachedAt;

    /**
     * The report, from a cache of up to {@link #CACHE_FOR}: the home page asks on every visit, and a full check makes
     * several docker calls and outbound requests. {@code fresh} runs the checks anyway (and refreshes the cache).
     * Concurrent callers wait for one running check instead of starting their own.
     */
    public synchronized SetupReport report(boolean fresh) {
        long now = clock.getAsLong();
        if (!fresh && cached != null && now - cachedAt < CACHE_FOR.toNanos()) return cached;
        SetupReport report = check();
        // Only a passing report is cached: a failure (e.g. Docker busy right after startup) must not linger for 30 s,
        // and once the user fixes something the next look shows it.
        cached = report.ready() ? report : null;
        cachedAt = clock.getAsLong();
        return report;
    }

    /** Runs every applicable check now (uncached). */
    public SetupReport check() {
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            PlayforgeProperties.SandboxConfig sandbox = props.sandbox();
            boolean dockerProvider = sandbox != null && "docker".equalsIgnoreCase(trim(sandbox.provider()));

            Pending dockerCheck = dockerProvider ? submit(exec, dockerSpec()) : null;
            List<Pending> others = new ArrayList<>();
            if (usesEngine("claude")) others.add(submit(exec, claudeSpec()));
            if (usesEngine("codex")) others.add(submit(exec, codexSpec()));
            others.add(submit(exec, workspaceSpec()));
            others.add(submit(exec, webSpec()));
            if (showcaseAvailable()) others.add(submit(exec, nodeSpec()));

            List<SetupReport.Check> checks = new ArrayList<>();
            if (dockerCheck != null) {
                SetupReport.Check d = await(dockerCheck);
                checks.add(d);
                List<Spec> dependent = new ArrayList<>();
                dependent.add(imageSpec());
                if (sandbox.egressEnabled()) dependent.add(gatewaySpec());
                List<Spec> reach = new ArrayList<>();
                if (sandbox.egressEnabled()) {
                    if (usesEngine("claude")) reach.add(reachSpec("claude-api", "Claude 服务连通", "api.anthropic.com"));
                    if (usesEngine("codex")) reach.add(reachSpec("codex-api", "Codex 服务连通", "chatgpt.com"));
                }
                if (d.ok()) {
                    List<Pending> pending = dependent.stream().map(s -> submit(exec, s)).toList();
                    List<SetupReport.Check> done = pending.stream().map(this::await).toList();
                    checks.addAll(done);
                    boolean gatewayUp = done.stream().anyMatch(c -> c.id().equals("gateway") && c.ok());
                    if (gatewayUp) {
                        reach.stream().map(s -> submit(exec, s, reachLimit())).toList().forEach(p -> checks.add(await(p)));
                    } else {
                        reach.forEach(s -> checks.add(failed(s, "网关没在运行，无法检查连通性")));
                    }
                } else {
                    dependent.forEach(s -> checks.add(failed(s, "Docker 不可用，无法检查")));
                    reach.forEach(s -> checks.add(failed(s, "Docker 不可用，无法检查")));
                }
            }
            others.forEach(p -> checks.add(await(p)));
            return SetupReport.of(checks);
        } finally {
            exec.shutdownNow(); // a hung docker call is killed by its own process timeout
        }
    }

    // ---- checks ----

    private Spec dockerSpec() {
        return new Spec("docker", "Docker", "启动 Docker Desktop，等它显示 Engine running 后点「重新检查」", () -> {
            String version = docker.serverVersion();
            if (version == null) return new Outcome(false, "Docker 没有响应（没安装或没启动）");
            return new Outcome(true, version.isBlank() ? "Docker 正在运行" : "Docker " + version + " 正在运行");
        });
    }

    private Spec imageSpec() {
        String image = trim(props.sandbox().image());
        return new Spec("image", "沙箱镜像",
                "运行 scripts/start.ps1，或 docker build --build-arg NPM_REGISTRY=https://registry.npmmirror.com/ -t "
                        + image + " sandbox",
                () -> docker.imageExists(image)
                        ? new Outcome(true, "镜像 " + image + " 已就绪")
                        : new Outcome(false, "找不到镜像 " + image));
    }

    private Spec gatewaySpec() {
        EgressGateway.Names names = EgressGateway.Names.APP;
        return new Spec("gateway", "网络网关",
                "后端会自动创建网关（每分钟检查一次），稍后点「重新检查」；仍失败时查看后端日志，参考运行手册「网络白名单」一节",
                () -> docker.findRunning(Map.of(EgressGateway.LABEL, names.labelValue())).isEmpty()
                        ? new Outcome(false, "网关容器 " + names.container() + " 没在运行")
                        : new Outcome(true, "网关容器 " + names.container() + " 正在运行"));
    }

    /** Budget of a reachability probe inside the gateway; the check's own deadline adds room for docker exec. */
    static final int REACH_PROBE_MILLIS = 8000;

    /**
     * Whether the model service answers the way sandboxes reach it: through the gateway's own proxy (127.0.0.1:3128
     * inside the gateway container), so the allowlist and a configured upstream proxy are on the path too. Fetching
     * directly from the gateway container skipped the upstream, and with the host only online through a proxy it
     * reported "unreachable" while generation worked.
     * <p>
     * It reads the service's Cloudflare diagnostics page /cdn-cgi/trace: no credentials, no quota, 200 when reachable,
     * and it tells which exit region the service sees. Not an API endpoint: those answer credential-less requests with
     * errors (chatgpt.com answered 451 "no_biscuit_no_service"), which once read as a region block while the service
     * was reachable. The script has no double quotes: Windows mangles them in process arguments.
     */
    static String reachScript(String host) {
        return "const net=require('net'),tls=require('tls'),h='" + host + "';"
                + "const fail=c=>{console.log('ERR '+c);process.exit(0)};"
                + "setTimeout(()=>fail('Timeout'),"+ REACH_PROBE_MILLIS + ");"
                + "const s=net.connect(3128,'127.0.0.1',()=>s.write('CONNECT '+h+':443 HTTP/1.1\\r\\nHost: '+h+':443\\r\\n\\r\\n'));"
                + "s.on('error',e=>fail(e.code||e.name));"
                + "s.once('data',d=>{const p=String(d).split(' ')[1];if(p!=='200')return fail('gateway '+p);"
                + "const t=tls.connect({socket:s,servername:h},()=>t.write('GET /cdn-cgi/trace HTTP/1.1\\r\\nHost: '+h+'\\r\\nConnection: close\\r\\n\\r\\n'));"
                + "let b='';t.on('data',x=>b+=x);t.on('error',e=>fail(e.code||e.name));"
                + "t.on('end',()=>{const m=/loc=(\\w+)/.exec(b);console.log((b.split(' ')[1]||'-')+' '+(m?m[1]:'-'));process.exit(0)})})";
    }

    private Spec reachSpec(String id, String label, String host) {
        String script = reachScript(host);
        return new Spec(id, label,
                "沙箱经网关出网（配置了上游代理时再经代理）：连不上时检查代理 / VPN 是否在运行、是否允许 Docker 的连接"
                        + "（上游代理要允许局域网连接），或者网络是否在抖动，稍后点「重新检查」",
                () -> {
                    List<String> out = new ArrayList<>();
                    docker.exec(EgressGateway.Names.APP.container(), List.of("node", "-e", script), null,
                            reachLimit(), new CancellationToken(), out::add);
                    String answer = out.stream().map(String::trim).filter(l -> !l.isEmpty()).reduce((a, b) -> b).orElse("");
                    if (answer.startsWith("ERR")) return new Outcome(false, "连不上 " + host + "（" + answer.substring(3).trim() + "）");
                    String[] parts = answer.split(" ");
                    if (parts[0].equals("200")) {
                        String region = parts.length > 1 && !parts[1].equals("-") ? "，服务看到的出口地区：" + parts[1] : "";
                        return new Outcome(true, "可以连到 " + host + region);
                    }
                    if (parts[0].matches("\\d{3}")) return new Outcome(false, host + " 返回了 HTTP " + parts[0]);
                    return new Outcome(false, "检查 " + host + " 时没有得到结果");
                });
    }

    private Spec claudeSpec() {
        return new Spec("claude", "Claude 凭证",
                "在宿主机运行 claude setup-token，把得到的 token 设为用户环境变量 " + TOKEN_ENV + "，然后重开终端、重启后端",
                () -> {
                    String token = env.apply(TOKEN_ENV); // only its presence is reported, never the value
                    return token != null && !token.isBlank()
                            ? new Outcome(true, "已设置环境变量 " + TOKEN_ENV)
                            : new Outcome(false, "没有设置环境变量 " + TOKEN_ENV);
                });
    }

    private Spec codexSpec() {
        String file = props.sandbox() == null ? null : trim(props.sandbox().codexAuthFile());
        return new Spec("codex", "Codex 凭证", "在宿主机执行 codex login", () -> {
            if (file == null || file.isEmpty()) return new Outcome(false, "没有配置 Codex 凭证文件路径");
            Path path = Path.of(file).toAbsolutePath().normalize();
            return Files.isRegularFile(path)
                    ? new Outcome(true, "找到 Codex 凭证 " + path)
                    : new Outcome(false, "找不到 Codex 凭证 " + path);
        });
    }

    private Spec workspaceSpec() {
        return new Spec("workspace", "工作区", "确认该目录存在且当前用户有写权限，或修改配置 playforge.workspace-root", () -> {
            Path dir = props.workspaceDir();
            try {
                Files.createDirectories(dir);
                Path probe = Files.createTempFile(dir, ".setup-check-", ".tmp");
                Files.delete(probe);
                return new Outcome(true, dir + " 可写");
            } catch (IOException | SecurityException e) {
                return new Outcome(false, dir + " 不可写（" + e.getClass().getSimpleName() + "）");
            }
        });
    }

    private Spec webSpec() {
        return new Spec("web", "网页界面", "cd web && npm ci && npm run build", () -> {
            Path index = props.webDir().resolve("index.html");
            return Files.isRegularFile(index)
                    ? new Outcome(true, "找到 " + index)
                    : new Outcome(false, "找不到 " + index);
        });
    }

    /** Adding a game to the showcase runs {@code node showcase/export.mjs}. */
    private Spec nodeSpec() {
        String node = showcase.nodeCommand();
        return new Spec("node", "Node.js（加入作品展）",
                "安装 Node.js 20+ 并确保后端进程的 PATH 里有 node，或在配置 playforge.showcase.node 指定 node 的完整路径",
                () -> {
                    String version = nodeVersion.apply(node);
                    if (version == null) return new Outcome(false, "运行不了 " + node + "（加入作品展需要它）");
                    return new Outcome(true, "Node.js " + (version.isBlank() ? "" : version + " ") + "可用（" + node + "）");
                });
    }

    // ---- plumbing ----

    private boolean showcaseAvailable() {
        return showcase != null && showcase.enabled() && Files.isRegularFile(showcase.scriptPath());
    }

    private boolean usesEngine(String name) {
        PlayforgeProperties.Engines e = props.engines();
        if (e == null) return false;
        return Stream.of(e.coder(), e.reviewer(), e.playerOrCoder(), e.judgeOrCoder())
                .anyMatch(n -> n != null && n.trim().equalsIgnoreCase(name));
    }

    private Pending submit(ExecutorService exec, Spec spec) {
        return submit(exec, spec, timeout);
    }

    private Pending submit(ExecutorService exec, Spec spec, Duration limit) {
        return new Pending(spec, exec.submit(spec.body()), System.nanoTime() + limit.toNanos(), limit);
    }

    /**
     * Deadline of a reachability check: the probe's own budget plus room for starting docker exec. A model service
     * reached through a proxy can take several seconds (chatgpt.com took about 5), longer than the other checks need.
     */
    private Duration reachLimit() {
        Duration probe = Duration.ofMillis(REACH_PROBE_MILLIS).plusSeconds(2);
        return probe.compareTo(timeout) > 0 ? probe : timeout;
    }

    private SetupReport.Check await(Pending p) {
        Spec s = p.spec();
        try {
            long left = Math.max(0, p.deadlineNanos() - System.nanoTime());
            Outcome o = p.future().get(left, TimeUnit.NANOSECONDS);
            return new SetupReport.Check(s.id(), s.label(), o.ok(), o.detail(), o.ok() ? null : s.fix());
        } catch (TimeoutException e) {
            p.future().cancel(true);
            Duration d = p.limit();
            String limit = d.toMillis() % 1000 == 0 ? d.toSeconds() + " 秒" : d.toMillis() + " 毫秒";
            return failed(s, "检查超时（超过 " + limit + "）");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String msg = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            return failed(s, "检查出错：" + msg);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed(s, "检查被中断");
        }
    }

    private static SetupReport.Check failed(Spec s, String detail) {
        return new SetupReport.Check(s.id(), s.label(), false, detail, s.fix());
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
