$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = (Resolve-Path "$PSScriptRoot/..").Path
$shell = "$root/build-dev/pntshell.exe"
$files = Get-ChildItem "$root/shell" -Recurse -File
if ((Test-Path $shell) -and !( $files | Where-Object LastWriteTime -gt (Get-Item $shell).LastWriteTime )) { return }
$sources = ($files | Where-Object Extension -eq '.cpp').FullName
$zig = if ($env:DESKBRIDGE_ZIG) { $env:DESKBRIDGE_ZIG } else { 'zig' }
& $zig c++ -std=c++20 -target aarch64-windows-gnu -O2 -s -fno-exceptions -fno-rtti -municode '-Wl,--subsystem,windows' `
    -DUNICODE -D_UNICODE -Wno-pragma-pack -Wno-switch -o $shell @sources -luser32 -lgdi32 -lshell32 -lole32 -luuid `
    -ladvapi32 -lwindowscodecs -lversion -lcomctl32 -lshlwapi -lsecur32 -lnetapi32
