# MacPilot

Control your Mac from an Android phone. Scroll through a window, type with your phone’s keyboard, or transfer files without sharing the screen.

[0.7.6 beta](https://github.com/qiongxiaoz/MacPilot/releases/tag/v0.7.6) · Android 10+ · macOS 14+ on Apple silicon · [简体中文](README.md)

## Downloads

**[Download for Mac (PKG)](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/MacPilot-0.7.6-macOS-arm64.pkg)** · **[Download for Android (APK)](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/MacPilot-0.7.6-Android.apk)** · [SHA256SUMS.txt](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/SHA256SUMS.txt)

To verify both installers, download all three files to one folder on your Mac and run `shasum -a 256 -c SHA256SUMS.txt` there. Both files should report `OK`.

- **Mac** — The package lacks a Developer ID signature and Apple notarization. macOS may block installation. Review [Apple’s guidance](https://support.apple.com/en-us/102445) before proceeding.
- **Android** — The release APK cannot replace a debug build signed with a different key. Uninstalling the old app erases local pairings and saved login details.

## Connect for the first time

1. Open the PKG on your Mac and the APK on your phone, or [build from source](#build-from-source). For two-way desktop audio, keep the Skydive Mobile Mic component selected and use macOS 14.2 or later.
2. Join the same Wi-Fi network on both devices. On the Mac, select **Same Network** and choose **Start Host → Add Phone**. Allow Screen Recording if you want to see the desktop.
3. On Android, tap **Scan QR Code** and confirm the device. Use **Connect Mac** on subsequent visits. For files and app controls without screen sharing, choose **Tools only**.

## Desktop and keyboard

Grant Accessibility on the Mac and enable mouse control and remote keyboard input in MacPilot. These permissions apply to all paired phones.

- Tap **Control** to click and scroll with one finger. Pinch to zoom and use two fingers to pan.
- Stop voice forwarding before typing. Tap a text field to open your keyboard. Return dismisses the keyboard without sending the message.
- If the keyboard stays closed, check the caret and tap **Remote keyboard** within 30 seconds. Some apps expose only the active window. A focus change inside that window can send edits to another field. Avoid entering sensitive information.

## Away from home

For cellular access, [configure a discovery service](DIRECT.md) and approve each phone on the Mac. Reconnect once on the same Wi-Fi to sync the settings. MacPilot sends the desktop, audio and files directly between paired devices. If the network blocks direct connections, try another network. There is no relay.

[Signing in to a locked Mac](mac/README.md#sign-in-to-a-locked-mac) requires separate approval. Keep the Mac awake. After a network interruption, leave the app in the foreground to reconnect.

## Codex voice (experimental)

Use the phone as the microphone and speaker while watching a Codex conversation on the Mac. For this mode, install **Skydive Mobile Mic** and use macOS 14.2 or later. End the call in Codex before stopping audio forwarding on the phone.

For a separate call without sharing the desktop, choose a read-only session or a project you approved on the Mac. Both modes use the Codex account on your Mac. Desktop control and file transfers work without an AI account.

## Build from source

Install [Xcode](https://developer.apple.com/xcode/), [uv](https://docs.astral.sh/uv/getting-started/installation/), JDK 17 and Android SDK 37.0 on your Mac.

```sh
git clone https://github.com/qiongxiaoz/MacPilot.git
cd MacPilot
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
(cd android && ./gradlew :app:assembleDebug)
./mac/build.sh
```

Run the Mac installer from the path printed by the build. Install `android/app/build/outputs/apk/debug/app-debug.apk` on Android. Keep the same signing identities when upgrading.

[Mac permissions](mac/README.md#set-up-voice-and-clicks) · [Troubleshooting](GETTING_STARTED.en.md#troubleshooting) · [Detailed guide in Chinese](README.zh-CN.md)

Based on [Skydive Mobile v0.4.5](https://github.com/kisara115522/Skydive-Mobile/tree/2a81232616eda1e65331849b193200f13cd7a58d). See the [MIT license](LICENSE), [third-party notices](shared/login/README.md#third-party-software) and `ThirdPartyNotices.txt` in the Mac app.
