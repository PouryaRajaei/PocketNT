# WinMou development

## Desktop quick settings

Click the wireless icon by the clock, press **Win+A**, or choose **Quick settings** in the app menu. The shell draws the panel inside the Windows desktop, including the frame sent to a paired TV. Use the trackpad or mouse to select a tile, refresh or scroll a list. Choose **Manage on phone** for Android permissions and advanced settings. Passwords and pairing confirmations stay on the phone.

* **Wi-Fi** shows recent results. Use the refresh icon for a fresh scan. Android requires precise location and Location enabled. On Android 11 and later, approve the proposed network in the system dialog. Android 10 uses a network suggestion. Enterprise networks use advanced settings.
* **Bluetooth** lists paired devices and starts discovery on refresh. The phone panel also provides a dedicated BLE scan. Select a discoverable device to pair. Android manages profile connections.
* **VPN** reports the app’s current default network. On Android 11 and later with IPsec tunnel support, enter the server hostname, IPsec identity, username and password for IKEv2/MSCHAPv2 with a publicly trusted server certificate. Android stores one profile for this app. Connecting may replace another VPN and affect other apps. The status includes other providers and does not verify individual routes.
* Brightness applies to app windows. The volume slider changes Android media volume.

The PowerShell build recompiles the ARM64 shell. Set `DESKBRIDGE_ZIG` to the path of a compatible Zig executable if needed. Run the separate probe with `adb shell am instrument -w -e quick yes com.pouryarajaei.deskbridge.probe/com.pocketnt.app.InputProbe` to check navigation without changing connections.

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
adb install -r build-dev/WinMou.apk
./scripts/desktop-dev.ps1 -Probe -BaseApk ../PocketNT-0.6.2.apk
adb install -r build-dev/InputProbe.apk
adb shell am instrument -w com.pouryarajaei.deskbridge.probe/com.pocketnt.app.InputProbe
adb uninstall com.pouryarajaei.deskbridge.probe
```

The probe runs on a physical Android 11+ device with a synthetic frame, IME insets, input events and a local test socket. It does not boot Windows. WinMou stores its Windows installation separately. To check the full workflow, run Windows setup, type in Notepad with the phone keyboard, rotate, hide and reopen the IME, and try single and double clicks with the trackpad.

## Monitor mode

Connect an independent display, switch Windows to the external display, then open the second menu page and select **Use phone while Windows stays on monitor**. Click inside the monitor window to focus it. The session service holds a partial wake lock while projecting. Input is delivered by Android to focused windows. When Android routes keys to the phone, refocus the monitor before typing. Test with the phone display off and check the monitor remains active. A lock screen or a disconnected display can interrupt projection. Return to the phone from the session notification.

## Transfer Windows snapshots

Save your work, then open **Windows snapshots → Save snapshot** in the desktop menu. Pick a location outside C that supports large files. Confirm to close Windows. After saving, tap **Share file** or transfer the .pntsnapshot file later using Android Files.

On a device with this feature, open **Windows snapshots → Restore snapshot** from setup or the desktop menu. Choose a trusted file. Restore needs space for a second, uncompressed drive and replaces the whole existing C drive after checking the contents. Save a separate snapshot first if you need to return to the previous drive.

The archive is unencrypted and includes installed software, the registry, profiles, documents and potentially signed-in accounts. The checksum detects damage but cannot identify the sender. Shared phone storage, external drives, Android preferences, running programs and unsaved edits are excluded. Windows starts a new session. Links outside C cannot be exported.

## Import a PocketNT drive

On first launch, choose **Import from PocketNT**. Shut down the guest in PocketNT before copying. After the license screen, use the Android folder picker to choose **PocketNT** with the summary **C:\**. Select the root that contains Windows, Users and Program Files. Tap **Use this folder**, then **Allow**. Leave the source Windows session off until the copy finishes. Android can keep the import running while you use other apps.

The importer reads the selected tree through Android DocumentsProvider. It uses a fresh staging directory, checks core system hives, the user profile and POCKETNT.JOURNAL, and compares SHA-256 digests of the source stream and the local copy. It rescans the directory metadata and checks the journal again before activating the drive. The runtime refreshes its own guest support binaries on the destination. A cancelled or failed copy can be retried from setup. Existing DeskBridge installations are never overwritten by this option.

This is a file migration. PocketNT 0.5.3 filters symbolic links, desktop.ini and files marked hidden from directory listings. The importer asks for known registry and profile paths explicitly. Other unlisted entries, NT extended attributes, Android preferences, shared drives and device-specific activations cannot be guaranteed. Keep the original until you have checked your applications and files. Drive D, if enabled separately, refers to shared phone storage.

The physical-device probe also exercises a separate fixture with a user profile, registry journal, test application, Unicode paths, cancellation and a mid-copy journal change. It never writes to the original PocketNT drive.

## Touchscreen mouse

Turn on Mouse in the desktop menu. Slide one finger to move the pointer. Tap anywhere to click at the pointer. For a right-click, hold one finger still or tap with two fingers. To drag, double-tap and hold the second tap, then move. A second contact presses immediately and keeps the button down until lift. A quick second release completes a double-click. Single taps wait up to 280 ms so a drag on a title bar does not maximize it. Use one finger for a left-button drag or two for a right-button drag. Slide two fingers together to scroll or pinch to zoom. Pointer speed and size remain in the menu. There is no floating mouse panel.
