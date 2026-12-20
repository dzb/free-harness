# PowerShell 薄封装 → 调用同目录的 check-structure.sh（仅转发参数与退出码，逻辑与 .sh 共用）。
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/Invoke-HarnessBash.ps1')
Invoke-HarnessBash -ScriptPath (Join-Path $PSScriptRoot 'check-structure.sh') -Arguments @($args)
