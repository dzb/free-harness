# 薄封装公共函数：查找 Git Bash，并把参数/退出码原样转发给同目录的 .sh 实现。
# Unix/Linux/CI 继续直接执行 .sh；Windows 原生入口 .ps1 只做转发，不复制业务逻辑。

function Resolve-HarnessBash {
    if ($env:HARNESS_BASH) {
        if (-not (Test-Path -LiteralPath $env:HARNESS_BASH)) {
            throw "HARNESS_BASH 指向的文件不存在: $env:HARNESS_BASH"
        }
        return $env:HARNESS_BASH
    }

    $candidates = New-Object System.Collections.Generic.List[string]

    # 1) PATH 中的 bash.exe（排除 WSL 的 System32\bash.exe）
    $bashCmd = Get-Command bash.exe -ErrorAction SilentlyContinue
    if ($bashCmd -and $bashCmd.Source -and ($bashCmd.Source -notmatch '\\System32\\bash\.exe$')) {
        $candidates.Add($bashCmd.Source)
    }

    # 2) 从 git.exe 位置推导 Git for Windows 安装根目录
    $gitCmd = Get-Command git.exe -ErrorAction SilentlyContinue
    if ($gitCmd -and $gitCmd.Source) {
        $gitBin = Split-Path -Parent $gitCmd.Source
        foreach ($d in @((Split-Path -Parent $gitBin), (Split-Path -Parent (Split-Path -Parent $gitBin)))) {
            if ($d) {
                $candidates.Add((Join-Path $d 'bin\bash.exe'))
                $candidates.Add((Join-Path $d 'usr\bin\bash.exe'))
            }
        }
    }

    # 3) 常见 Git for Windows 安装位置
    $roots = @($env:ProgramFiles, ${env:ProgramFiles(x86)},
        $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Programs' } else { $null }))
    foreach ($root in $roots) {
        if ($root) {
            $candidates.Add((Join-Path $root 'Git\bin\bash.exe'))
            $candidates.Add((Join-Path $root 'Git\usr\bin\bash.exe'))
        }
    }
    $candidates.Add('C:\Program Files\Git\bin\bash.exe')
    $candidates.Add('C:\Program Files\Git\usr\bin\bash.exe')

    $seen = @{}
    foreach ($candidate in $candidates) {
        if (-not $candidate) { continue }
        $key = $candidate.ToLowerInvariant()
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = $true
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    throw "未找到 Git Bash (bash.exe)。请安装 Git for Windows，或设置环境变量 HARNESS_BASH 指向 bash.exe。"
}

function Invoke-HarnessBash {
    param(
        [Parameter(Mandatory = $true)][string]$ScriptPath,
        [string[]]$Arguments = @()
    )
    $bash = Resolve-HarnessBash
    $resolved = (Resolve-Path -LiteralPath $ScriptPath).Path -replace '\\', '/'
    & $bash $resolved @Arguments
    $code = $LASTEXITCODE
    if ($null -eq $code) { $code = 0 }
    exit $code
}
