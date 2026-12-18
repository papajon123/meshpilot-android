## MeshPilot 0.15.0

MeshPilot is an independent Android client for MeshCentral servers.

- **Terminal keys.** Tap the first button on the terminal key strip to access Home, End, PgUp, PgDn, Delete and F1–F12. ([#165](https://github.com/papajon123/meshpilot-android/pull/165))
- **Network changes.** When Android switches networks, MeshPilot checks the control connection to the server. If the server does not reply within five seconds, MeshPilot tries to restore the connection. You may need to sign in again. ([#152](https://github.com/papajon123/meshpilot-android/pull/152))
- **Terminal and file recovery.** After the device list refreshes, you can reconnect if your permissions allow it. Terminal keeps the scrollback but starts a new shell. Files keeps the previous directory read-only until a fresh listing arrives. Retry paused transfers manually. ([#151](https://github.com/papajon123/meshpilot-android/pull/151))
- **Desktop sessions.** If the Agent closes a desktop session before the first frame, MeshPilot shows the reason and frees the session slot. ([#158](https://github.com/papajon123/meshpilot-android/pull/158))
- **Clipboard feedback.** MeshPilot distinguishes a missing clipboard value from an empty string or a timeout. An Agent acknowledgement does not confirm that the remote clipboard changed. ([#162](https://github.com/papajon123/meshpilot-android/pull/162))
- **Message permissions.** The device inspector explains when missing Chat/Notify permission is the only reason you cannot send a message. ([#163](https://github.com/papajon123/meshpilot-android/pull/163))

This is a prerelease. Clipboard exchange remains unverified on MeshCentral 1.3.2. In an isolated Linux test, reads timed out and an acknowledged write left the clipboard unchanged. Live Intel AMT event delivery and testing on real Intel AMT hardware are still pending. See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md).
