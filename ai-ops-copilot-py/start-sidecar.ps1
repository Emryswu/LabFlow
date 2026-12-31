<#
.SYNOPSIS
    一键启动 LabFlow Python AI Ops Copilot Sidecar 微服务（默认绑定 127.0.0.1:18081）。
.DESCRIPTION
    1. 自动清空本机可能失效的 HTTP_PROXY/HTTPS_PROXY/ALL_PROXY 并设置 NO_PROXY=*；
    2. 使用独立虚拟环境 ai-ops-copilot-py\.venv 启动 FastAPI (uvicorn)；
    3. 支持通过 -Port / -AdapterMode / -JavaBackendUrl 参数切换端口与模式。
#>
param(
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 18081,
    [ValidateSet("sandbox", "live")]
    [string]$AdapterMode = "sandbox",
    [string]$JavaBackendUrl = "http://127.0.0.1:18080",
    [switch]$Reload
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($env:LABFLOW_SIDECAR_SHARED_SECRET)) {
    throw "Set LABFLOW_SIDECAR_SHARED_SECRET to the same private random secret as Java before starting."
}
$SidecarDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$UvicornExe = Join-Path $SidecarDir ".venv\Scripts\uvicorn.exe"

if (-not (Test-Path $UvicornExe)) {
    throw "未找到虚拟环境 uvicorn：$UvicornExe。请先在该目录下创建 .venv 并安装 requirements.txt。"
}

# 彻底绕过本地失效代理，确保与 Spring Boot 回环直连零干扰
$env:HTTP_PROXY = ""
$env:HTTPS_PROXY = ""
$env:ALL_PROXY = ""
$env:http_proxy = ""
$env:https_proxy = ""
$env:all_proxy = ""
$env:NO_PROXY = "*"
$env:LABFLOW_ADAPTER_MODE = $AdapterMode
$env:LABFLOW_BACKEND_URL = $JavaBackendUrl

Write-Host "Starting LabFlow AI Ops Copilot Sidecar at http://${BindHost}:${Port} (mode=$AdapterMode)..." -ForegroundColor Cyan
Write-Host "Java Spring Boot 联调参数：--labops.ai-copilot.enabled=true --labops.ai-copilot.base-url=http://${BindHost}:${Port}" -ForegroundColor Green

Push-Location $SidecarDir
try {
    $uvicornArgs = @("labflow_ai_copilot.app:app", "--host", $BindHost, "--port", "$Port")
    if ($Reload) {
        $uvicornArgs += "--reload"
    }
    & $UvicornExe @uvicornArgs
} finally {
    Pop-Location
}
