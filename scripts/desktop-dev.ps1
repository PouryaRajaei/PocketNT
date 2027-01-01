# PowerShell 7. Build the Android UI against the verified native 0.6.2 payload.
param([switch]$Probe, [string]$BaseApk = "$PSScriptRoot/../../PocketNT-0.6.2.apk")
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = (Resolve-Path "$PSScriptRoot/..").Path
$base = (Resolve-Path $BaseApk).Path
if ((Get-FileHash $base).Hash -ne '06885509b89dd9d80a345537bf85908d106870ca2a4145af4ebb343ee6368add') { throw 'Expected upstream PocketNT-0.6.2.apk' }
$sdk = "$env:LOCALAPPDATA/Android/Sdk"
$bt = "$sdk/build-tools/36.1.0"
$android = "$sdk/platforms/android-36/android.jar"
$env:JAVA_HOME = "C:/Program Files/Android/Android Studio/jbr"
$jdk = "$env:JAVA_HOME/bin"
$out = "$root/build-dev"
$work = "$out/$([guid]::NewGuid())"
New-Item -ItemType Directory -Path "$work/gen","$work/classes","$work/dex" | Out-Null
Push-Location $work
try {
    $id = 'com.pouryarajaei.deskbridge'
    $name = if ($Probe) { "InputProbe" } else { "DeskBridge" }
    $xml = Get-Content "$root/app/AndroidManifest.xml" -Raw
    if (!$xml.Contains('android:versionName="0.6.2"')) { throw 'Update the native payload first' }
    if ($Probe) {
        $id += ".probe"
        $xml = $xml.Replace("</manifest>", '<instrumentation android:name="com.pocketnt.app.InputProbe" android:targetPackage="com.pouryarajaei.deskbridge.probe" /></manifest>')
        Copy-Item "$root/tests/android-input/InputProbe.java" gen
    }
    $xml.Replace('com.pocketnt.app.files',"$id.files").Replace('com.pocketnt.app.documents',"$id.documents").Replace('com.pocketnt.app.apps',"$id.apps").Replace('@drawable/ic_launcher','@drawable/ic_menu_external') | Set-Content AndroidManifest.xml
    Copy-Item "$root/app/res" res -Recurse
    (Get-Content res/values/strings.xml -Raw).Replace('>PocketNT</string>', '>DeskBridge Dev</string>') | Set-Content res/values/strings.xml
    & "$bt/aapt2.exe" compile --dir res -o compiled.zip
    & "$bt/aapt2.exe" link -o dev.apk -I $android --manifest AndroidManifest.xml --rename-manifest-package $id --java gen --debug-mode compiled.zip
    Get-ChildItem "$root/app/src",gen -Recurse -Filter *.java | ForEach-Object { '"' + $_.FullName.Replace('\','/') + '"' } | Set-Content sources.txt
    & "$jdk/javac.exe" --release 17 -encoding UTF-8 -classpath $android -d classes '@sources.txt'
    & "$jdk/jar.exe" cf code.jar -C classes .
    & "$bt/d8.bat" --release --min-api 26 --lib $android --output dex code.jar
    & "$jdk/jar.exe" xf $base lib assets
    & "$root/scripts/desktop-shell.ps1"
    Copy-Item "$out/pntshell.exe" assets/pntshell.exe -Force
    $ndk = if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME } else { "$sdk/ndk/27.2.12479018" }
    & "$root/scripts/desktop-kernel.ps1" -Ndk $ndk
    Copy-Item "$out/kernel/pocketnt" lib/arm64-v8a/libpocketnt.so -Force
    & "$jdk/jar.exe" uf dev.apk -C dex classes.dex lib assets
    & "$bt/zipalign.exe" -f -P 16 4 dev.apk aligned.apk
    & "$root/scripts/check-pages.ps1" "$work/aligned.apk"
    & "$bt/apksigner.bat" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$out/$name.apk" aligned.apk
    & "$bt/apksigner.bat" verify "$out/$name.apk"
} finally { Pop-Location }
