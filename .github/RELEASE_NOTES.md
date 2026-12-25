## MeshPilot 0.15.1

MeshPilot is an independent Android client for MeshCentral servers.

- **Terminal input.** Returning to an Agent or SSH terminal or rotating the screen clears stale Ctrl state and restores keyboard focus. Reconnecting while the keyboard is composing text no longer causes the next session to drop input. ([#172](https://github.com/papajon123/meshpilot-android/pull/172))
- **Switching shells.** Before switching shells in an active Agent terminal, MeshPilot asks for confirmation. Switching ends the session and clears the visible history in that tab. ([#180](https://github.com/papajon123/meshpilot-android/pull/180))
- **Cancelled downloads.** A cancelled download stays cancelled even if Android grants access to the destination later. ([#178](https://github.com/papajon123/meshpilot-android/pull/178))
- **Damaged downloads.** If the saved bytes differ from the download, MeshPilot reports whether it deleted the damaged copy, marked it with `.partial` or left it in place. Delete any damaged copy before retrying. ([#177](https://github.com/papajon123/meshpilot-android/pull/177))
- **Clipboard permissions.** When your permissions clearly rule out writing to the remote clipboard, MeshPilot explains why and stops the write locally. You can still request the clipboard contents. ([#173](https://github.com/papajon123/meshpilot-android/pull/173)) ([#179](https://github.com/papajon123/meshpilot-android/pull/179))

This is a prerelease. Clipboard exchange remains unverified on MeshCentral 1.3.2. An Agent acknowledgement does not confirm that the remote clipboard changed. A locally blocked write sends no request, so it cannot confirm a server denial. [MeshCentral 1.3.3 compatibility checks](https://github.com/papajon123/meshpilot-android/issues/183) remain incomplete. Live Intel AMT event delivery and testing on real Intel AMT hardware are still pending. See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md).
