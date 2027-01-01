# In-app Mac sign-in

**English** · [简体中文](README.zh-CN.md) · [Project home](../../README.md) · [Set up Screen Sharing](../../mac/README.md#sign-in-to-a-locked-mac)

The Android and iOS clients share a self-contained `Viewer.html`. The Android app loads the local resource into an isolated WebView. The iOS app uses a nonpersistent WKWebView. The primary video decoder, pairing and microphone remain native. No web server or browser account is required.

## Session boundaries

- A paired phone opens the viewer only after the host reports a locked session with Screen Sharing enabled and the user confirms the Mac. Restrict Screen Sharing to your own account on trusted networks. Never expose port 5900 to the internet.
- **Android direct access (both ends 0.7.3 or later).** [Approve each phone on the Mac](../../mac/README.md#sign-in-to-a-locked-mac) after syncing the login public key over local Wi-Fi. Each attempt uses a fresh challenge signed with the Android Keystore key after biometric verification. The biometric data stays on the phone. The Mac checks the paired device, separate sign-in grant and lock state before connecting only to its own Screen Sharing service at `127.0.0.1:5900`. The encrypted direct session carries sign-in data and status. This adds no public listener or relay and requires no signaling server changes.
- **Tailscale hostname mode.** After a signed resume, native code validates DNS results as Tailscale addresses and checks the chosen address against the paired host’s report. It opens a private TCP connection to port 5900 and monitors pairing and lock status over a separate authenticated connection.
- Both routes require Apple Remote Desktop user authentication. The RFB library authenticates with macOS. The local page uses credentials only for the current attempt. The signaling service never receives the password.
- The page cannot fetch remote scripts or initiate network requests. It uses a fixed message channel, disables clipboard exchange, and never requests or receives the WSS pairing secret. Authentication errors terminate the attempt. There is no retry loop for a login.
- On unlock, HD resumes automatically and login input stops. The read-only Screen Sharing session stays open to avoid immediate relocking. Revocation, a status timeout, disconnection or backgrounding closes the in-app session. Start a new sign-in if the Mac locks again. External viewers use independent private connections.
- The current Mac user must already be logged in and the Mac must be awake. Sign in locally after a restart. FileVault preboot and switching users are unsupported. Test on a physical device before relying on the app. Automated tests use no real Mac password.

The build plugin in `build.mjs` disables the optional WebCodecs H.264 startup check in noVNC’s `core/util/browser.js`. Some Android WebViews leave the probe pending and block the local account page. The native HD decoder is independent. The pinned upstream source and the build-time change are included in the rebuild instructions below.

## Saved sign-in on Android

MacPilot for Android 0.7.4 and later offers two options on the built-in direct sign-in page on supported phones running Android 11 or later. Both are off by default. They work with the existing MacPilot 0.7.3 host. Tailscale hostname mode and iOS still require manual entry.

1. Enter the Mac account and password manually the first time. Select **Remember account** to prefill just the account next time. Select **Save password** to remember both. After Screen Sharing accepts the credentials, the app encrypts the selected information with a key in Android Keystore and stores it on this phone only, outside backups.
2. On the next sign-in, confirm the Mac and complete strong biometric verification. With a saved password, the app attempts Screen Sharing authentication once. If it fails, sign in manually.
3. If macOS still shows the lock screen, tap the system password field and check that the cursor is inside it. Tap **Fill and press Return** within 10 seconds of selecting the field. It works once, up to 90 seconds after authentication. Never fill on a black screen or when focus is unclear. If the button is unavailable, use the phone keyboard.

To delete the saved information without unpairing, choose **Manage Pairing → Clear Saved Sign-In Info**. Forgetting or replacing the pairing also clears it. Revoking access on the Mac does not remotely erase the phone’s saved credentials.

## Display selection and rendering

After authentication the viewer requests updates for the selected monitor. The Mac supplies its display arrangement, including the physical bounds of compatible mixed-density pairs. The viewer uses the server’s display descriptors or a layout matching the complete framebuffer. Unrecognized layouts keep the full desktop available. Native readers overlap up to four ordered 64 KiB chunks with rendering. The viewer stops requesting video after HD playback takes over.

## Rebuild

Run these commands here in a clean checkout with Node.js and npm. The checked-in bundle means neither platform needs Node.js to build its app.

```sh
npm ci --ignore-scripts
npm run build
node displays.test.mjs
git diff --exit-code -- Viewer.html
```

The wrapper relies on version-specific negotiation and framebuffer hooks. Review them and rerun the Android and iOS offline tests before changing the dependency. The test APK uses an in-memory peer and never opens a desktop socket.

## Third-party software

The pinned [noVNC 1.7.0 source archive](https://registry.npmjs.org/@novnc/novnc/-/novnc-1.7.0.tgz) provides the RFB implementation under MPL-2.0. The source is also available from [noVNC](https://github.com/novnc/noVNC/tree/v1.7.0). The package lock records its integrity. The source for the app-specific adapter is in `viewer.js` and `displays.mjs`. The generated HTML contains the upstream notices, authors, MPL-2.0 text and bundled pako notice.
