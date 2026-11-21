# PlayForge one-step start (Windows PowerShell).
#   powershell -ExecutionPolicy Bypass -File scripts\start.ps1
# Checks the prerequisites, builds what is missing (sandbox image, web UI), then starts the backend with the real
# engines. It never reads or prints credentials: the backend reads PLAYFORGE_CLAUDE_TOKEN and ~/.codex/auth.json itself.
param([switch]$CheckOnly)  # -CheckOnly: only report what is missing; build and start nothing
# Native tools (java -version, docker) write to stderr; every step checks $LASTEXITCODE instead.
$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
$image = if ($env:PLAYFORGE_IMAGE) { $env:PLAYFORGE_IMAGE } else { 'playforge-sandbox:p4' }
$registry = if ($env:NPM_REGISTRY) { $env:NPM_REGISTRY } else { 'https://registry.npmmirror.com/' }

function Step($msg) { Write-Host "==> $msg" -ForegroundColor Cyan }
function Fail($msg) { Write-Host "x $msg" -ForegroundColor Red; exit 1 }
function Need($cmd, $hint) { if (-not (Get-Command $cmd -ErrorAction SilentlyContinue)) { Fail "找不到 $cmd：$hint" } }

Step '检查依赖'
Need java '安装 JDK 21 或更高版本（https://adoptium.net/）'
Need node '安装 Node.js 20 或更高版本（https://nodejs.org/）'
Need docker '安装并启动 Docker Desktop（https://www.docker.com/products/docker-desktop/）'
$javaVersion = ((& java -version 2>&1) | ForEach-Object { "$_" } | Select-Object -First 1) -replace '.*"(\d+).*', '$1'
if ([int]$javaVersion -lt 21) { Fail "Java 版本是 $javaVersion，需要 21 或更高" }

Step '检查 Docker 是否在运行'
& docker info --format '{{.ServerVersion}}' *> $null
if ($LASTEXITCODE -ne 0) { Fail 'Docker 没有在运行：先打开 Docker Desktop，等它显示 Engine running 再重试' }

Step "检查沙箱镜像 $image"
& docker image inspect $image *> $null
if ($LASTEXITCODE -ne 0 -and $CheckOnly) { Write-Host '!  镜像不存在（去掉 -CheckOnly 运行会自动构建）' -ForegroundColor Yellow }
elseif ($LASTEXITCODE -ne 0) {
    Write-Host "   镜像不存在，开始构建（首次约 10–20 分钟，需要下载 Chromium）"
    & docker build --build-arg "NPM_REGISTRY=$registry" -t $image (Join-Path $root 'sandbox')
    if ($LASTEXITCODE -ne 0) { Fail '镜像构建失败，见上方输出；镜像源不可用时可设置环境变量 NPM_REGISTRY 后重试' }
}

Step '检查前端'
if (-not (Test-Path (Join-Path $root 'web\dist\index.html')) -and $CheckOnly) { Write-Host '!  前端还没有构建（去掉 -CheckOnly 运行会自动构建）' -ForegroundColor Yellow }
elseif (-not (Test-Path (Join-Path $root 'web\dist\index.html'))) {
    Push-Location (Join-Path $root 'web')
    try {
        & npm ci; if ($LASTEXITCODE -ne 0) { Fail 'npm ci 失败' }
        & npm run build; if ($LASTEXITCODE -ne 0) { Fail '前端构建失败' }
    } finally { Pop-Location }
}

if (-not [Environment]::GetEnvironmentVariable('PLAYFORGE_CLAUDE_TOKEN', 'Process') -and
    -not [Environment]::GetEnvironmentVariable('PLAYFORGE_CLAUDE_TOKEN', 'User')) {
    Write-Host '!  没有设置 PLAYFORGE_CLAUDE_TOKEN：先运行 claude setup-token，把结果设为用户环境变量，再重开终端' -ForegroundColor Yellow
}
if (-not (Test-Path (Join-Path $HOME '.codex\auth.json'))) {
    Write-Host '!  没有找到 Codex 登录凭证：在本机执行 codex login' -ForegroundColor Yellow
}

if ($CheckOnly) { Step '检查完成'; exit 0 }
Step '启动后端（真实引擎），打开 http://localhost:8090/setup 查看自检结果'
Push-Location (Join-Path $root 'backend')
try { & .\mvnw.cmd -q spring-boot:run '-Dspring-boot.run.profiles=real' } finally { Pop-Location }
