# DeskBridge development

Clone the fork, add the upstream remote once, and use develop for integration.

```sh
git remote add upstream https://github.com/everettjf/PocketNT.git
git switch develop
git switch -c feature/my-change
# Commit the change and test it before integration.
git push -u origin feature/my-change
git switch develop
git merge --no-ff feature/my-change
git push origin develop
```

## Bring upstream changes into the fork

Start with a clean working tree. Stop on any failed command. Resolve conflicts on develop, keep the personal changes and rerun the device tests before pushing. If main has diverged, inspect the commits before proceeding.

```sh
git fetch origin
git fetch upstream main
git switch main
git merge --ff-only origin/main
git merge --ff-only upstream/main
git push origin main
git switch develop
git merge --ff-only origin/develop
git merge --no-ff main
# Test, then push develop.
```

## Local Android build

Use PowerShell 7.3+, Android Studio with its bundled JDK, SDK 36, build-tools 36.1.0 and the local Android debug key. The script compiles this fork's Android code and resources. It uses only lib and assets from the pinned [upstream Android build](https://github.com/everettjf/PocketNT/releases/tag/v0.6.2). For native changes use the full toolchain in scripts/build_apk.sh. Review compatibility and the pinned hash whenever updating the base.

```powershell
./scripts/desktop-dev.ps1 -BaseApk ../PocketNT-0.6.2.apk
adb install -r build-dev/DeskBridge.apk
./scripts/desktop-dev.ps1 -Probe -BaseApk ../PocketNT-0.6.2.apk
adb install -r build-dev/InputProbe.apk
adb shell am instrument -w com.pouryarajaei.deskbridge.probe/com.pocketnt.app.InputProbe
adb uninstall com.pouryarajaei.deskbridge.probe
```

The probe runs on a physical Android 11+ device with a synthetic frame, IME insets, input events and a local test socket. It does not boot Windows. DeskBridge Dev stores its Windows installation separately. To check the full workflow, run Windows setup, type in Notepad with the phone keyboard, rotate, hide and reopen the IME, and try single and double clicks with the trackpad.

## Monitor mode

Connect an independent display, switch Windows to the external display, then open the second menu page and select **Use phone while Windows stays on monitor**. Click inside the monitor window to focus it. The session service holds a partial wake lock while projecting. Input is delivered by Android to focused windows. When Android routes keys to the phone, refocus the monitor before typing. Test with the phone display off and check the monitor remains active. A lock screen or a disconnected display can interrupt projection. Return to the phone from the session notification.
