param(
    [string]$RunPrefix = "",
    [string]$OutDir = "",
    [switch]$IncludeRecheck
)

# 从仓库根目录一键复跑 SimpleCLI 工具串行/并行对照：
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\run-tool-parallel-comparison.ps1
# 默认依次执行：
#   1) W1/W2/W3/M1/R1/R2：A、B、B、A 四个区块，每区块预热 5 批 + 正式 30 批（run-id <前缀>-1）
#   2) N1（4/8 请求 × 50/200ms 本地回环服务）：同样四区块（run-id <前缀>-2）
#   3) 独立探针验证运行：记录并发峰值、每文件最大写入数、顺序和池容量（run-id <前缀>-probe）
#   4) ToolParallelCorrectnessTest 正确性测试
# 加 -IncludeRecheck 时，再起两个独立 JVM 对简历引用场景（N1 8×200ms）分别按 BAAB、ABBA 复测。
# 生产代码、并发上限和审批策略不会被本脚本修改；所有输出只写到仓库 output 目录或 -OutDir。

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

if ([string]::IsNullOrWhiteSpace($RunPrefix)) {
    $RunPrefix = "rerun-" + (Get-Date -Format "yyyyMMdd-HHmmss")
}
if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $repoRoot "output\tool-parallel-comparison\samples"
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$logDir = Join-Path $repoRoot ("output\tool-parallel-comparison\logs-" + $RunPrefix)
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Invoke-MvnTest {
    param(
        [string]$Label,
        [string]$TestSelector,
        [string[]]$Extra = @()
    )
    $log = Join-Path $logDir ($Label + ".log")
    $mvnArgs = @(
        "-pl", "simple-coding-agent", "-am",
        "-Dtest=$TestSelector",
        "-Dsurefire.failIfNoSpecifiedTests=false",
        "-DskipTests=false"
    ) + $Extra + @("test")
    Write-Host ("=== " + $Label + " ===")
    & mvn @mvnArgs *> $log
    if ($LASTEXITCODE -ne 0) {
        Write-Host ("FAILED: " + $Label + "，日志: " + $log)
        exit $LASTEXITCODE
    }
    Write-Host ("OK: " + $Label)
}

$common = @(
    "-Dsimplecli.tool.comparison=true",
    "-Dsimplecli.tool.comparison.out=$OutDir"
)

Invoke-MvnTest -Label ($RunPrefix + "-1") -TestSelector "ToolSerialParallelComparisonTest" -Extra ($common + @(
    "-Dsimplecli.tool.comparison.scenarios=W1,W2,W3,M1,R1,R2",
    "-Dsimplecli.tool.comparison.blocks=ABBA",
    "-Dsimplecli.tool.comparison.run-id=$RunPrefix-1"
))

Invoke-MvnTest -Label ($RunPrefix + "-2") -TestSelector "ToolSerialParallelComparisonTest" -Extra ($common + @(
    "-Dsimplecli.tool.comparison.scenarios=N1",
    "-Dsimplecli.tool.comparison.blocks=ABBA",
    "-Dsimplecli.tool.comparison.run-id=$RunPrefix-2"
))

Invoke-MvnTest -Label ($RunPrefix + "-probe") -TestSelector "ToolSerialParallelComparisonTest#probeObservations" -Extra ($common + @(
    "-Dsimplecli.tool.comparison.probe=true",
    "-Dsimplecli.tool.comparison.run-id=$RunPrefix-probe"
))

Invoke-MvnTest -Label ($RunPrefix + "-correctness") -TestSelector "ToolParallelCorrectnessTest"

if ($IncludeRecheck) {
    Invoke-MvnTest -Label ($RunPrefix + "-recheck-baab") -TestSelector "ToolSerialParallelComparisonTest" -Extra ($common + @(
        "-Dsimplecli.tool.comparison.scenarios=N1",
        "-Dsimplecli.tool.comparison.n1=8x200",
        "-Dsimplecli.tool.comparison.blocks=BAAB",
        "-Dsimplecli.tool.comparison.run-id=$RunPrefix-recheck-baab"
    ))
    Invoke-MvnTest -Label ($RunPrefix + "-recheck-abba") -TestSelector "ToolSerialParallelComparisonTest" -Extra ($common + @(
        "-Dsimplecli.tool.comparison.scenarios=N1",
        "-Dsimplecli.tool.comparison.n1=8x200",
        "-Dsimplecli.tool.comparison.blocks=ABBA",
        "-Dsimplecli.tool.comparison.run-id=$RunPrefix-recheck-abba"
    ))
}

Write-Host ""
Write-Host ("完成。原始 CSV 目录: " + $OutDir)
Write-Host ("日志目录: " + $logDir)
Write-Host "汇总命令：按 summary 口径只统计 warmup=false 的样本（每模式 60 个），P95 取升序第 ceil(0.95*n) 项。"
