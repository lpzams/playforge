# 评测集

固定的 24 句话（8 类游戏 × 易、中、难），用来回答"这个平台生成游戏的成功率到底是多少"。做法参考了 OpenGame-Bench 等游戏生成评测：固定任务集、自动试玩、统一的成功标准。

## 怎么跑

先按 [docs/runbook.md](../docs/runbook.md) 用真实引擎启动后端（端口 8090），然后：

```bash
node eval/run.mjs --label baseline                  # 全部 24 条，同时跑 2 条（和沙箱池大小一致）
node eval/run.mjs --label quick --only snake-1,jump-1
node eval/run.mjs --label baseline --report-only    # 只根据已保存的结果重新生成报告
```

- 每条的结果一出来就保存到 `eval/results/<label>/<id>.json`。中途断了（关机、限速、后端重启）重新运行同一命令即可：已完成的跳过，还在跑的接着等。
- 报告写到 `eval/results/<label>/report.md` 和 `summary.json`，这两个文件会提交；每条的原始事件日志只留在本地。
- 全部 24 条会真实调用 Claude 和 Codex，按每条 3–5 分钟估算，同时跑 2 条大约 1 小时，会消耗订阅额度。

## 指标

| 指标 | 含义 |
|---|---|
| 成功率 | 运行状态为 SUCCEEDED：能构建、能加载、接入探针、无报错、画面不空白、按键有反应、能重开，并且 AI 试玩员的断言通过（或修复轮数用完后按硬性检查放行） |
| 一次通过率 | 审查和试玩都没有要求修改就通过 |
| 用时 | 从开始执行到结束，中位数和平均值 |
| 修复轮数 | 按审查意见修了几轮、按试玩报告修了几轮 |
| AI 试玩拦下的问题 | 硬性检查已经通过、但 AI 试玩员实际玩时发现问题的游戏数，以及其中最终被修好的数量 |
| token | 每条平均输入、输出 token（Claude 和 Codex 合计） |
| 失败原因 | 整体超时、某步骤出错、试玩修复后仍未通过（附失败的检查项）等 |

## 对比实验：美术指引的效果

写代码的提示词默认带"美术指引"（配色、精灵图、粒子反馈、无外部素材）。要衡量它的效果，用同一批题目各跑一次，比较报告里的"AI 评委平均分"（尤其画面分）和成功率：

```bash
# 关闭美术指引启动后端（在 backend 目录）
./mvnw spring-boot:run -Dspring-boot.run.profiles=real "-Dspring-boot.run.arguments=--playforge.prompt.art-direction=false"
node eval/run.mjs --label no-art --only arcade-1,catch-1,jump-1,shoot-1

# 正常（开启）启动后端
node eval/run.mjs --label art --only arcade-1,catch-1,jump-1,shoot-1
```

## 对比实验：单 Agent 对照组

`--pipeline single` 创建的项目走单 Agent 流程：同样的模型、提示词、沙箱和美术指引写一遍代码，然后用同一套硬性检查和 AI 试玩员测一遍，但**只记录、不修复**，无论结果如何都提交并导出预览（不经审查和修复循环时会交到用户手里的东西）。报告标题会注明"单 Agent 对照"；这时"成功率"只表示交付了，质量要看试玩结果和评委分。

```bash
node eval/run.mjs --label solo --pipeline single --only arcade-1,catch-1,jump-1,shoot-1
node eval/run.mjs --label full --only arcade-1,catch-1,jump-1,shoot-1
```

两边的 AI 试玩脚本是各自根据自己的代码写的，不是同一份，比较时要说明。
