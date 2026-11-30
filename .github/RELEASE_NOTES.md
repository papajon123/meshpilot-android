## MeshPilot 0.13.1

MeshPilot is an independent Android client for MeshCentral servers.

- **Readable file sizes:** the Files screen and the transfer queue show sizes, transfer progress and the batch download total in the system short format (for example "4.5 GB" or "700 MB of 4.5 GB") instead of raw byte counts, in every app language and for screen readers.
- **Refused file sessions close:** when the computer cannot start a file session, the session is closed with that reason, like a terminal session, instead of showing "The file session has ended" and keeping one of the two session slots.
- **Preparing for RuStore:** every tagged release now also builds and verifies a signed APK for RuStore with the same application identity and no GitHub update check. It is being prepared for submission; MeshPilot is not in RuStore yet.

Application identity and signing certificate are unchanged. This remains a prerelease; physical-phone and Windows acceptance are tracked separately.

See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md).
