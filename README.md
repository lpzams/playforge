# PlayForge：一句话生成真的能玩的小游戏

输入一句话，比如"一个躲陨石的太空飞船游戏"，PlayForge 会让 **Claude 写代码、Codex 审查、AI 试玩员在真实浏览器里亲自玩一局**。发现问题就自动打回修复，最终得到一个验证过、能直接玩的 H5 小游戏；最后再由 AI 评委看截图给出好玩度建议。之后可以继续用文字修改，也可以直接在游戏画面上框出要改的地方；改坏了可以回到任意一版，做好的游戏可以下载或加入作品展。

**👉 在线作品展：https://lpzams.github.io/playforge/**（可以直接玩，也能展开看每个游戏是怎么一步步生成的）

## 和"AI 生成网页"有什么不同

大多数代码生成平台把"编译通过"当作成功。PlayForge 关心的是**生成出来的东西能不能用**：

- **多 Agent 交叉检查**：Claude 写代码，Codex 独立审查。阻塞问题会打回修复，审查意见冲突时以客观的试玩结果为准。
- **AI 真的去玩**：每个游戏都必须实现一个探针接口 `window.__GAME_PROBE__`。试玩脚本用 Playwright 打开游戏，读取状态、模拟按键、截图，检查能否加载、画面是否空白、按键有没有反应、能否重新开始、有没有报错。
- **AI 亲自玩一局**：硬性检查通过后，Claude 读游戏代码，写一段 Playwright 试玩脚本，像玩家一样玩一局（例如贪吃蛇会自己追着食物走），按需求断言"吃到食物会加分""撞墙会结束""空格能重开"。断言由平台记录，不靠模型自己说"通过了"；脚本自身出错只算"无结论"，不会冤枉一个好游戏。
- **AI 评委**：最后由 Claude 看试玩截图，从契合度、难度、画面、反馈感打分并给出改进建议。只做参考，不卡门。
- **失败就修**：硬性检查或 AI 实玩没通过的具体原因（例如"按住左键 400ms，玩家位置没有任何变化"）交给 Claude 修复，修好后重新试玩；修复轮数用完时以客观的硬性检查为准。

作品展的 4 个游戏里，Codex 审查拦下了 2 个真实 bug（接金币和打砖块都出现了"游戏结束后按空格不能直接重开"），都在交付前自动修好；每个游戏都由 AI 试玩员亲自玩过一局（7–9 项检查）。

## 从"能跑"到"好用"

第一版达标后，对照同类产品和游戏生成评测，补齐了日常使用要用到的部分：

- **评测集与成功率**：固定 24 句话（8 类游戏 × 易、中、难），自动生成、自动试玩，报告成功率、一次通过率、用时、修复轮数、AI 试玩拦下的问题、token 和失败原因（见 [eval/](eval/README.md)）。
- **一键启动 + 自检页**：`scripts/start.ps1` / `scripts/start.sh` 检查依赖、补齐镜像和前端后启动；`/setup` 逐项显示是否就绪、怎么补，包括模型服务连通性。
- **回到某一版**：秒级、不消耗额度；回退产生一个新版本而不是改写历史，之后照常接着改。
- **下载**：这一版的源码 zip，或构建好、可直接放到静态网站的游戏 zip。
- **一键加入作品展**：把游戏导出进 `showcase/site`，页面给出提交推送命令；推送由人来做。
- **失败之后**：一键"重试这一版"或"换个说法"，并按失败原因给出一行建议（超时、试玩修不好、模型服务出错、Docker 不稳定）。
- **不知道写什么时**：首页有 8 条示例，以及按游戏类型填空的模板。
- **成本可见**：每一版显示用时和 Claude / Codex 的 token 用量，生成中实时累加。
- **美术指引**：写代码的提示词要求统一配色、代码绘制的精灵、打击反馈、不用外部素材；可以关闭，用评测对比开关前后的效果。
- **沙箱失效自动续跑**：生成中容器意外消失（例如 Docker Desktop 重启），换一个新容器从中断的步骤接着做。

## 做大游戏：可证明、能收敛、记得住、看得见

用一个多房间的 3D 动作游戏《蛊途》做标杆，连续迭代了十几版，暴露出来的问题都改成了平台能力：

- **和"直接用 Agent"的对照实验**：同一句需求跑两次，一次走完整平台，一次单 Agent 直接交付。对照组同样经过试玩，并用和平台第一轮完全相同的 Codex 审查做一次只记录的审计，相当于用同一把尺子量。架构讲解页把每一步标在架构图上，说清差别是哪一环拦下的。
- **接着修 / 接着写**：失败的版本不必从头重来。审查或试玩出错时保留已写好的代码，从审查接着修；写代码超时也先把写了一半的代码存回工作区，下一版从半成品接着写。
- **审查一定收敛**：大游戏每轮从头审，问题越审越多（7 → 3 → 4）。现在只有第一轮全面审查，之后的复审只看上一轮的问题有没有修好、修复有没有改坏别的地方，其余新发现降为建议（同一个游戏变成 3 → 1 → 1）。
- **3D 画面**：游戏模板内置 Three.js 体素工具包，以及镜像里的 CC0 3D 模型库（KayKit：9 个带 76–95 个动画的角色、203 个地牢模块，按固定 commit 拉取）。AI 只把用到的模型拷进游戏，游戏照样离线运行。提示词要求每个动作都有对应的动画。无显卡的试玩浏览器会自动降到半分辨率。
- **评委看到的就是玩家看到的**：截图时临时切回全分辨率；探针可以声明 `scenes`（例如 `combat`、`boss`），让试玩员直达核心玩法再截图。硬性检查会逐个进入这些场景，场景坏了同样会被拦下。
- **跨版本的需求记录 `GAME.md`**：每一版都在新容器里开始，写代码的 AI 只知道这一版的需求。现在每个游戏仓库里有一份平台维护的 `GAME.md`，记录历次需求、每版试玩验证过的功能和还没处理的审查意见。写代码前先读，审查把删掉以前的功能算作回归，试玩员会抽查以前版本的功能。文件只由平台写，AI 改了会被还原。

## 工作流程

```mermaid
flowchart LR
    A[一句话需求] --> B[Claude 写代码]
    B --> C{Codex 审查}
    C -- 有阻塞问题 --> D[Claude 修复] --> C
    C -- 通过 / 3 轮上限 --> E{硬性检查}
    E -- 通过 --> H{AI 实玩一局}
    E -- 未通过 --> F[Claude 按试玩报告修复] --> E
    H -- 未通过 --> F
    H -- 通过 --> J[AI 评委看截图打分] --> G[git 提交 + 在线预览]
```

## 架构

```mermaid
flowchart TB
    subgraph Host[宿主机]
      W[Vue 3 前端] -- REST / SSE --> S[Spring Boot 后端]
      S --> O[编排器：可恢复状态机]
      O --> DB[(H2：Run / Step / 事件日志)]
      O --> G[(每个游戏一个 git 仓库)]
    end
    subgraph Pool[Docker 预热容器池]
      C1[Claude Code CLI]
      C2[Codex CLI]
      P[Playwright + Chromium 试玩脚本]
      T[游戏模板 + 探针 SDK]
    end
    O -- docker exec / tar 同步 --> Pool
```

## 技术要点

| 主题 | 做法 |
|---|---|
| 可恢复编排 | 用纯函数 `RunPlanner` 根据步骤历史决定下一步，每一步落库。进程崩溃或重启后从断点续跑，不重复提交。正常关机时 Run 保持"运行中"，下次启动自动恢复 |
| 护栏 | 审查最多 3 轮、试玩修复最多 2 次、单步看门狗超时、整次 Run 超时、限速错误指数退避重试、可随时取消 |
| 沙箱 | CLI 跑在 Docker 预热池里，每个容器只用一次就销毁。代码用 tar 流同步，拒绝 `..`、`.git` 的大小写变体、符号链接和 Windows 非法文件名。被强制关闭后残留的容器，下次启动时自动清理 |
| 试玩的可信度 | 先在不按键的情况下观察一段时间作为对照，按住按键期间持续采样，所以有东西自己在动时不会误判；能识别"只改变方向"的操作（贪吃蛇），某个键在当前状态下合理地无效时，先换个状态再试；只检测画布区域，不会被页面样式骗过。另有 15 个"故意出问题/容易误判的游戏"样本做回归 |
| AI 试玩员 | 确定性部分（脚本断言）卡门，不确定部分（评委打分）只报告：用工程手段约束大模型的不确定性。试玩脚本每次 Run 只写一次、修复后复用，评委只给最终通过的版本打分，控制额度消耗 |
| 圈选修改（多模态） | 在游戏画面上框出要改的地方再写意见。游戏在不透明源的沙箱里，截图通过注入的"桥"脚本用带随机数的 postMessage 取得；框选换算成游戏代码的画布像素坐标，连同带编号红框的截图一起交给 Claude |
| 安全 | 凭证只以环境变量名传入容器，事件流统一脱敏。预览运行在 CSP 沙箱里（不透明源），生成的游戏无法调用平台 API。前端把 AI 输出一律当纯文本渲染 |
| 网络白名单 | 沙箱容器放在没有外网路由的 Docker 内部网络里，唯一出口是一个只放行 HTTPS、按域名白名单过滤的网关容器（Node 标准库写的 CONNECT 代理）。只设代理环境变量是君子协定，内部网络让绕过代理也连不出去；被拒绝的请求按步骤出现在生成过程里 |
| 实时 | SSE 推送全过程，支持 `Last-Event-ID` 断线续传；同一份事件日志也是作品展"生成过程"的数据来源 |
| 沙箱失效续跑 | 步骤失败时先问沙箱是否还活着；容器没了就不算这一步失败，换新容器从该步骤续跑，最多换 2 次 |
| 评测 | 通过平台自己的 REST 接口和事件流跑固定题集；每条结果落盘、可断点续跑；连续两条因同一引擎错误失败就熔断，不白耗额度 |
| 自检 | 每项独立、5 秒超时，接口不返回 500；从网关容器（沙箱真正的出口）访问模型服务不需要凭证的诊断页，不耗额度，并显示服务看到的出口地区 |
| 版本回退 | `git reset --hard` 到旧提交、再 `--soft` 回原 HEAD 后提交，得到一个新版本；每版成功时存档构建产物，回退只拷回存档，不用沙箱和模型 |
| 审查收敛 | 第 0 轮全面审查；复审把上一轮的阻塞问题交给审查者，只有"没修好 / 修复改坏了 / 游戏崩溃或功能缺失"才算阻塞，其余记为建议 |
| 跨版本记忆 | 进度留在数据库里由状态机管，不进容器；"答应过玩家什么"写进游戏仓库的 `GAME.md`，提交前由后端按数据库重新生成，写代码后如被改动就按 HEAD 还原 |
| 对照实验 | Run 带 `pipeline` 字段：`SINGLE` 只写一次代码，试玩和审计都只记录不打回，和 `FULL` 用同一套提示词、沙箱和审查标准 |

## 技术栈

- **后端**：Java 21、Spring Boot 3.5、MyBatis-Plus、H2 + Flyway、JGit、Docker CLI
- **AI**：Claude Code CLI（写代码）、Codex CLI（审查），都在容器里使用个人订阅
- **试玩**：Playwright + Chromium、自定义探针协议、pngjs
- **游戏模板**：Vite、Phaser、Three.js（体素工具包 + 模型工具包）、KayKit CC0 模型库
- **前端**：Vue 3、TypeScript、Vite（无 UI 组件库，和作品展同一套视觉）
- **测试**：后端 460+（JUnit 5，含真实 Docker 集成测试和沙箱隔离检查）、前端 130+（Vitest）、出口网关 13、评测指标 7（node:test）

## 项目结构

```
backend/    Spring Boot 后端：编排、引擎、沙箱、试玩、API
web/        Vue 3 本地平台（新建、实时过程、预览、继续修改、圈选修改、回退、下载、自检）
sandbox/    沙箱镜像：Dockerfile、游戏模板 + 探针 SDK、试玩脚本 run.mjs、故障样本、出口网关
showcase/   作品展：导出脚本 + 静态站点（GitHub Pages）
eval/       评测集：24 条题目、运行器、指标计算、评测报告
scripts/    一键启动脚本（PowerShell / bash）
docs/       需求决策、设计文档、分阶段实施计划、运行手册
```

## 快速开始

需要 JDK 21+、Node 20+、Docker Desktop，以及两份登录凭证：`claude setup-token` 的结果设为用户环境变量 `PLAYFORGE_CLAUDE_TOKEN`（设置后重开终端）；在本机执行 `codex login`。

```bash
# Windows
powershell -ExecutionPolicy Bypass -File scripts\start.ps1
# macOS / Linux / Git Bash
./scripts/start.sh
```

脚本检查依赖，缺沙箱镜像或前端就自动构建（首次构建镜像约 10–20 分钟），然后用真实引擎启动后端。只想看缺什么、不构建不启动：加 `-CheckOnly` / `--check`。

启动后打开 http://localhost:8090/setup ，全部就绪再去首页生成；没就绪的项会写明怎么补。

脚本不适用时手动启动：

1. 构建沙箱镜像：`docker build --build-arg NPM_REGISTRY=https://registry.npmmirror.com/ -t playforge-sandbox:p4 sandbox`
2. 构建前端：`cd web && npm install && npm run build`
3. 启动后端：`cd backend && ./mvnw spring-boot:run -Dspring-boot.run.profiles=real`
4. 打开 http://localhost:8090/setup

详见 [docs/runbook.md](docs/runbook.md)。

## 文档

- [需求与关键决策](docs/decisions.md)：为什么选这个题目，每个技术选择的取舍
- [方案设计](docs/superpowers/specs/2026-11-08-playforge-design.md)
- 分阶段实施计划：[P1 编排核心](docs/superpowers/plans/2026-11-08-p1-orchestration-core.md) · [P2 真实引擎 + 沙箱](docs/superpowers/plans/2026-11-09-p2-real-engines-sandbox.md) · [P3 AI 试玩](docs/superpowers/plans/2026-11-10-p3-ai-playtest.md) · [P4 前端](docs/superpowers/plans/2026-11-15-p4-web-frontend.md) · [P5a AI 试玩员](docs/superpowers/plans/2026-11-16-p5a-ai-playtester.md) · [P5b 本地平台改版](docs/superpowers/plans/2026-11-16-p5b-local-platform.md) · [P5c 圈选修改](docs/superpowers/plans/2026-11-16-p5c-markup-edits.md)
- P8 设计：[自检](docs/superpowers/specs/2026-11-21-p8-2-setup-check.md) · [回到某一版](docs/superpowers/specs/2026-11-22-p8-3-restore.md) · [下载与作品展](docs/superpowers/specs/2026-11-22-p8-4-export.md) · [重试、示例、成本](docs/superpowers/specs/2026-11-22-p8-5-7-retry-examples-cost.md)
- 之后的设计与记录：[P7 出口白名单](docs/superpowers/specs/2026-11-20-p7-egress-allowlist-design.md) · [P10 对照实验与架构讲解](docs/superpowers/specs/2026-11-23-p10-compare-and-architecture.md) · [标杆游戏](docs/superpowers/specs/2026-11-24-benchmark-roguelike-design.md) · [《蛊途》迭代观察记录](docs/superpowers/specs/2026-11-25-gutu-voxel-design.md)
- [评测集](eval/README.md)
- [运行手册与验收记录](docs/runbook.md)
