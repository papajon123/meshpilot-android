## MeshPilot 0.14.3

MeshPilot is an independent Android client for MeshCentral servers.

- **Intel AMT desktop access.** During an open session, MeshPilot checks access again when permissions or the connection change. It hides the desktop while viewing access is uncertain and ends the session if it cannot confirm access. ([#115](https://github.com/papajon123/meshpilot-android/pull/115))
- **Safer file uploads.** Computer Agent and SFTP uploads stop when the destination listing shows a matching name. You can retry with a different name. A file that the listing missed or that appeared after the check can still be overwritten. ([#120](https://github.com/papajon123/meshpilot-android/pull/120))
- **Recovery from an unreadable saved sign-in.** MeshPilot explains the problem and lets you sign in again to the affected profile. Other saved profiles remain available. ([#121](https://github.com/papajon123/meshpilot-android/pull/121))
- **Empty files in folder downloads.** MeshPilot verifies that empty files can be downloaded before including them in a completed folder. If verification fails, the folder remains marked as partial and keeps the files already verified. ([#126](https://github.com/papajon123/meshpilot-android/pull/126))
- **File transfer completion.** Fixed a timing issue that could skip the folder refresh after a computer Agent or SFTP upload, or leave a temporary ZIP on the computer after a folder download. This includes archives that MeshPilot rejects. ([#94](https://github.com/papajon123/meshpilot-android/issues/94))

This is a prerelease. Live Intel AMT event delivery and testing on real Intel AMT hardware are still pending. See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md).
