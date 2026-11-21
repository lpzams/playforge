#!/usr/bin/env bash
# PlayForge one-step start (macOS / Linux / Git Bash).
#   ./scripts/start.sh
# Checks the prerequisites, builds what is missing (sandbox image, web UI), then starts the backend with the real
# engines. It never reads or prints credentials: the backend reads PLAYFORGE_CLAUDE_TOKEN and ~/.codex/auth.json itself.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
image="${PLAYFORGE_IMAGE:-playforge-sandbox:p4}"
registry="${NPM_REGISTRY:-https://registry.npmmirror.com/}"
check_only=0; [ "${1:-}" = "--check" ] && check_only=1   # --check: only report what is missing

step() { printf '\033[36m==> %s\033[0m\n' "$1"; }
fail() { printf '\033[31mx %s\033[0m\n' "$1"; exit 1; }
warn() { printf '\033[33m!  %s\033[0m\n' "$1"; }
need() { command -v "$1" >/dev/null 2>&1 || fail "找不到 $1：$2"; }

step '检查依赖'
need java '安装 JDK 21 或更高版本（https://adoptium.net/）'
need node '安装 Node.js 20 或更高版本（https://nodejs.org/）'
need docker '安装并启动 Docker（https://docs.docker.com/get-docker/）'
java_major="$(java -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')"
[ "${java_major:-0}" -ge 21 ] || fail "Java 版本是 ${java_major}，需要 21 或更高"

step '检查 Docker 是否在运行'
docker info --format '{{.ServerVersion}}' >/dev/null 2>&1 || fail 'Docker 没有在运行：先启动 Docker 再重试'

step "检查沙箱镜像 $image"
if ! docker image inspect "$image" >/dev/null 2>&1 && [ $check_only = 1 ]; then
  warn "镜像不存在（去掉 --check 运行会自动构建）"
elif ! docker image inspect "$image" >/dev/null 2>&1; then
  echo '   镜像不存在，开始构建（首次约 10–20 分钟，需要下载 Chromium）'
  docker build --build-arg "NPM_REGISTRY=$registry" -t "$image" "$root/sandbox" \
    || fail '镜像构建失败，见上方输出；镜像源不可用时可设置环境变量 NPM_REGISTRY 后重试'
fi

step '检查前端'
if [ ! -f "$root/web/dist/index.html" ] && [ $check_only = 1 ]; then
  warn "前端还没有构建（去掉 --check 运行会自动构建）"
elif [ ! -f "$root/web/dist/index.html" ]; then
  (cd "$root/web" && npm ci && npm run build) || fail '前端构建失败'
fi

[ -n "${PLAYFORGE_CLAUDE_TOKEN:-}" ] || warn '没有设置 PLAYFORGE_CLAUDE_TOKEN：先运行 claude setup-token，把结果设为环境变量'
[ -f "$HOME/.codex/auth.json" ] || warn '没有找到 Codex 登录凭证：在本机执行 codex login'

[ $check_only = 1 ] && { step '检查完成'; exit 0; }
step '启动后端（真实引擎），打开 http://localhost:8090/setup 查看自检结果'
cd "$root/backend"
exec ./mvnw -q spring-boot:run -Dspring-boot.run.profiles=real
