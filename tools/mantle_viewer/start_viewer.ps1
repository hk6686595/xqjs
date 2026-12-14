# 启动象棋军师 · MantleDB 云端设备/活跃查看器（Tkinter GUI）。
# 用 pythonw 无控制台窗口运行；脚本在本目录下的 mantle_viewer.py。
# 用法: powershell -ExecutionPolicy Bypass -File tools\mantle_viewer\start_viewer.ps1

$ErrorActionPreference = 'Stop'

$viewer = Join-Path $PSScriptRoot 'mantle_viewer.py'
if (-not (Test-Path $viewer)) {
    Write-Error "找不到查看器脚本: $viewer"
    exit 1
}

# 优先 pythonw（GUI 不起黑窗），退回 python。
$exe = $null
$cmd = Get-Command pythonw -ErrorAction SilentlyContinue
if ($cmd -ne $null) {
    $exe = $cmd.Source
} else {
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if ($cmd -ne $null) {
        $exe = $cmd.Source
    }
}
if ($exe -eq $null) {
    Write-Error "未找到 Python，请先安装 Python 3 并加入 PATH。"
    exit 1
}

# 依赖只有标准库（tkinter/urllib/sqlite3），无需 pip 安装。
Start-Process -FilePath $exe -ArgumentList @($viewer) -WorkingDirectory $PSScriptRoot
Write-Host "已启动 mantle_viewer（$exe）"
