param([string]$Ndk, [switch]$PageTest)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = (Resolve-Path "$PSScriptRoot/..").Path
$dir = "$root/build-dev/kernel"
New-Item -ItemType Directory -Force $dir | Out-Null
$bin = "$Ndk/toolchains/llvm/prebuilt/windows-x86_64/bin".Replace('\','/')
$compiler = "$bin/clang++.exe"
$files = Get-ChildItem "$root/kernel/src","$root/kernel/src/nt","$root/kernel/src/win32k" -File | Where-Object Extension -CIn '.cpp','.S'
$target = 'pocketnt'
if ($PageTest) {
    $target = 'host-pages'
    $files = @($files | Where-Object FullName -ne (Resolve-Path "$root/kernel/src/main.cpp").Path)
    $files += Get-Item "$root/tests/android-input/host_pages.cpp"
}
$objects = @()
$rules = @(
    "cxx = $compiler"
    'rule compile'
    '  command = "$cxx" --target=aarch64-linux-android29 -std=c++20 -ffixed-x18 -fno-sanitize=shadow-call-stack -O2 -DNDEBUG -fno-rtti -MD -MF $out.d -c $in -o $out'
    '  depfile = $out.d'
    '  deps = gcc'
    'rule link'
    '  command = "$cxx" --target=aarch64-linux-android29 -static -Wl,-z,noexecstack -Wl,--image-base=0x1F00000000 -Wl,--wrap=mmap -Wl,--wrap=mmap64 -Wl,-z,max-page-size=16384 -s $in -o $out'
)
foreach ($file in $files) {
    $obj = $file.Directory.Name + '-' + $file.Name + '.o'
    $src = $file.FullName.Replace('\','/').Replace(':','$:').Replace(' ','$ ')
    $rules += "build ${obj}: compile $src"
    $objects += $obj
}
$rules += "build ${target}: link $objects"
$rules | Set-Content "$dir/build.ninja" -Encoding utf8
& ninja -C $dir -j 6 $target
