package dev.playforge.setup;

import dev.playforge.config.PlayforgeProperties;
import dev.playforge.process.ProcessRunner;
import dev.playforge.sandbox.docker.CliDockerOps;
import dev.playforge.sandbox.docker.DockerOps;
import dev.playforge.sandbox.docker.EgressGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * Checks the prerequisites of the current configuration (Docker, sandbox image, egress gateway, Claude token,
 * Codex credentials, workspace, web build). Only applicable checks are reported; each runs on its own virtual
 * thread with a time limit, and a check that throws or hangs only fails itself. Never reveals the token's value.
 */
@Service
public class SetupChecker {

    static final String TOKEN_ENV = "PLAYFORGE_CLAUDE_TOKEN";

    private final PlayforgeProperties props;
    private final Function<String, String> env;
    private final DockerOps docker;
    private final Duration timeout;

    @Autowired
    public SetupChecker(PlayforgeProperties props, ProcessRunner runner) {
        this(props, System::getenv, new CliDockerOps(runner, props.sandbox().dockerCommand(), System::getenv),
                Duration.ofSeconds(5));
    }

    /**
     * @param env     host environment lookup (normally {@code System::getenv})
     * @param timeout limit of each check
     */
    public SetupChecker(PlayforgeProperties props, Function<String, String> env, DockerOps docker, Duration timeout) {
        this.props = props;
        this.env = env;
        this.docker = docker;
        this.timeout = timeout;
    }

    private record Outcome(boolean ok, String detail) {}

    private record Spec(String id, String label, String fix, Callable<Outcome> body) {}

    private record Pending(Spec spec, Future<Outcome> future, long deadlineNanos) {}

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

            List<SetupReport.Check> checks = new ArrayList<>();
            if (dockerCheck != null) {
                SetupReport.Check d = await(dockerCheck);
                checks.add(d);
                List<Spec> dependent = new ArrayList<>();
                dependent.add(imageSpec());
                if (sandbox.egressEnabled()) dependent.add(gatewaySpec());
                if (d.ok()) {
                    List<Pending> pending = dependent.stream().map(s -> submit(exec, s)).toList();
                    pending.forEach(p -> checks.add(await(p)));
                } else {
                    dependent.forEach(s -> checks.add(failed(s, "Docker 不可用，无法检查")));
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

    // ---- plumbing ----

    private boolean usesEngine(String name) {
        PlayforgeProperties.Engines e = props.engines();
        if (e == null) return false;
        return Stream.of(e.coder(), e.reviewer(), e.playerOrCoder(), e.judgeOrCoder())
                .anyMatch(n -> n != null && n.trim().equalsIgnoreCase(name));
    }

    private Pending submit(ExecutorService exec, Spec spec) {
        return new Pending(spec, exec.submit(spec.body()), System.nanoTime() + timeout.toNanos());
    }

    private SetupReport.Check await(Pending p) {
        Spec s = p.spec();
        try {
            long left = Math.max(0, p.deadlineNanos() - System.nanoTime());
            Outcome o = p.future().get(left, TimeUnit.NANOSECONDS);
            return new SetupReport.Check(s.id(), s.label(), o.ok(), o.detail(), o.ok() ? null : s.fix());
        } catch (TimeoutException e) {
            p.future().cancel(true);
            String limit = timeout.toMillis() % 1000 == 0 ? timeout.toSeconds() + " 秒" : timeout.toMillis() + " 毫秒";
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
