# P8-2 设计：一键启动 + 自检页

日期：2026-11-21

## 为什么

现在要跑起来得自己装 JDK、Node、Docker，手动构建 3.6 GB 的沙箱镜像，配好 Claude token 和 Codex 登录，任何一步漏了，症状都是"新建游戏后过一会儿失败"，看不出缺什么。目标：一条命令启动；缺什么，页面上直接说缺什么、怎么补。

## 关键取舍：不用 docker compose 打包后端

后端要调用 Docker 创建沙箱、把宿主机路径（Codex 凭证、网关脚本）挂载进沙箱。如果后端本身跑在容器里，就得挂载 `/var/run/docker.sock`——等于把宿主机 root 权限交给后端容器，和 P7 的隔离思路相反；而且容器里看到的路径不是宿主机路径，挂载会错位。所以：后端照旧跑在宿主机上，用**启动脚本**补齐前置条件，用**自检接口 + 自检页**把状态说清楚。

## 接口约定

`GET /api/setup` → 200：

```json
{
  "ready": false,
  "checks": [
    { "id": "docker", "label": "Docker", "ok": true, "detail": "Docker 29.1.3 正在运行", "fix": null },
    { "id": "image", "label": "沙箱镜像", "ok": false, "detail": "找不到镜像 playforge-sandbox:p4", "fix": "运行 scripts/start.ps1，或 docker build --build-arg NPM_REGISTRY=https://registry.npmmirror.com/ -t playforge-sandbox:p4 sandbox" }
  ]
}
```

- `ready` = 所有检查都 `ok`。
- 检查项（`id` 固定，前端按 id 排序显示）：
  | id | 何时检查 | ok 的条件 | detail / fix 要点 |
  |---|---|---|---|
  | `docker` | 沙箱 provider=docker | Docker 守护进程有响应 | fix：启动 Docker Desktop |
  | `image` | provider=docker | 配置的镜像存在（`docker image inspect`） | fix：构建命令（见上） |
  | `gateway` | provider=docker 且 egress 开启 | 网关容器在运行 | fix：后端会自动创建；仍失败时看后端日志/运行手册"网络白名单" |
  | `claude-api` / `codex-api` | provider=docker、egress 开启、且用到该引擎 | 从网关容器访问服务的 Cloudflare 诊断页 `/cdn-cgi/trace`（不需要凭证、不耗额度），返回 200 | detail 显示服务看到的出口地区；连不上 = 代理没覆盖 Docker 流量或网络抖动。（初版探测 API 地址、把不带凭证时的 451 "no_biscuit_no_service" 误读成地区封锁，已改。）网关不在时标为"无法检查"。**后加的**：评测时 Codex 因代理出口地区被 OpenAI 拒绝（451）而全部失败，而原来的自检只看凭证文件在不在，显示"都准备好了" |
  | `claude` | 写代码引擎=claude | 环境变量 PLAYFORGE_CLAUDE_TOKEN 非空（**绝不返回 token 内容**） | fix：`claude setup-token` 后设置用户环境变量，重开终端 |
  | `codex` | 审查引擎=codex | Codex 凭证文件存在 | fix：在宿主机执行 `codex login` |
  | `workspace` | 总是 | 工作区目录可写 | detail 显示路径 |
  | `web` | 总是 | web/dist/index.html 存在 | fix：`cd web && npm run build`（不就绪时自检页本身也看不到，主要给接口用） |
- 不适用的项（例如 provider=local 时的 docker/image/gateway，引擎为 demo 时的 claude/codex）**不出现在列表里**。
- 每个检查独立、带超时（Docker 命令 ≤ 5 秒），一个检查出错只把这一项标为不通过（detail 写原因），不影响其他项，接口本身不返回 500。

## 前端

- 首页顶部：`ready=false` 时显示一条简洁提示"还有 N 项没准备好，生成会失败"，链接到自检页；`ready=true` 时不显示任何东西。接口请求失败（后端没起来）时不显示提示（页面本来也打不开）。
- 自检页 `/setup`：逐项列出，通过的打勾、不通过的显示 detail 和 fix（fix 里的命令用等宽字体、可复制），顶部一个"重新检查"按钮。视觉沿用现有页面（Gemini 风格、简洁、不用 UI 组件库）。
- 顶栏加一个"自检"入口。

## 启动脚本（scripts/start.ps1、scripts/start.sh）

依次：检查 java/node/docker 命令；Docker 没在运行就提示启动；镜像不存在就构建（带国内 npm 镜像参数，可用环境变量覆盖）；`web/dist` 不存在就 `npm ci && npm run build`；最后用 real 配置启动后端，并提示打开 http://localhost:8090/setup。脚本不读、不打印任何凭证。
