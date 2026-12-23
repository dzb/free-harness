# PowerShell 薄封装 → 调用同目录的 start.sh（仅转发参数与退出码，逻辑与 .sh 共用）。
# Linux/macOS 继续直接用 start.sh；本文件只在 Windows 起转发作用。
# lib 查找兼容两种布局：仓库（..\..\scripts\lib）与发行包（..\scripts\lib）。
$ErrorActionPreference = 'Stop'
$lib = @(
    (Join-Path $PSScriptRoot '..\..\scripts\lib\Invoke-HarnessBash.ps1'),
    (Join-Path $PSScriptRoot '..\scripts\lib\Invoke-HarnessBash.ps1')
) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $lib) { throw '未找到 scripts/lib/Invoke-HarnessBash.ps1' }
. $lib
Invoke-HarnessBash -ScriptPath (Join-Path $PSScriptRoot 'start.sh') -Arguments @($args)