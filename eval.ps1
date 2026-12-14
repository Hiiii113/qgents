<#
.SYNOPSIS
  启动 Qgents Agent 独立评测（不启 Web 端口、不跑后台定时任务）。
.EXAMPLE
  $env:EVAL_DB_URL = "jdbc:mysql://127.0.0.1:13306/qgents_eval?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC"
  ./eval.ps1 --suite memory --base-url https://api.deepseek.com --model deepseek-chat --experiment baseline-v1
  ./eval.ps1 --suite coding --profile deepseek-chat --repeat 3 --no-timeout
  ./eval.ps1 -SkipCompile --case coding-debug-misleading-symptom --baseline 20261213-120000-deepseek-chat-ab12cd
#>
param(
    [switch]$SkipCompile,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$EvalArgs
)

$ErrorActionPreference = "Stop"

# 使用独立的评测库与数据目录（遵循 ADR-0004，禁止写入日常库）
if (-not $env:PROJECT_DATA_ROOT) {
    $env:PROJECT_DATA_ROOT = (Join-Path $PSScriptRoot "data\eval-runtime")
}
# Docker 沙箱绑定挂载使用 PROJECT_DATA_DOCKER_HOST_ROOT，必须与 PROJECT_DATA_ROOT 指向同一目录。
if (-not $env:PROJECT_DATA_DOCKER_HOST_ROOT) {
    $env:PROJECT_DATA_DOCKER_HOST_ROOT = ($env:PROJECT_DATA_ROOT -replace '\\', '/')
}

$argLine = ($EvalArgs | ForEach-Object {
    if ($_ -match '\s') { '"' + $_ + '"' } else { $_ }
}) -join ' '

if ($SkipCompile) {
    mvn -q exec:java `
        "-Dexec.mainClass=qg.qgent.eval.EvalMain" `
        "-Dexec.args=$argLine"
} else {
    mvn -q compile exec:java `
        "-Dexec.mainClass=qg.qgent.eval.EvalMain" `
        "-Dexec.args=$argLine"
}
