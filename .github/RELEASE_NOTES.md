## MeshPilot 0.14.1

MeshPilot is an independent Android client for MeshCentral servers.

- **Keep controlling the desktop when the computer user's input is locked:** the phone's pointer, keyboard and session controls remain usable when the Windows agent locks the computer user's mouse and keyboard. The top bar shows the lock status ([#79](https://github.com/papajon123/meshpilot-android/pull/79)).
- **Double-click on Windows and Linux:** double taps and the Double click button now open folders, files and shortcuts as expected. macOS behaviour is unchanged ([#76](https://github.com/papajon123/meshpilot-android/pull/76)).
- **Recover terminal and file session slots:** sessions that the agent ends before becoming usable close automatically, with its explanation when available. Sessions that worked before stay available for an explicit reconnect ([#75](https://github.com/papajon123/meshpilot-android/pull/75)).
- **End Intel AMT sessions when their device group is deleted:** the stream closes, the last picture is cleared and Retry cannot reopen it. Other access changes during a session can still apply with a delay; the remaining part of [#58](https://github.com/papajon123/meshpilot-android/issues/58) is deferred ([#88](https://github.com/papajon123/meshpilot-android/pull/88)).
- Build dependencies and GitHub Actions have also been updated.

**Verification and limitations:** all five required Android checks passed on the reviewed source before the version bump. The optional live acceptance workflow on MeshCentral 1.3.2 passed five of seven ordinary cases; two stopped during test-profile login persistence preparation. This is partial evidence, not a claim of full MeshCentral 1.3.2 compatibility. Intel AMT support has been tested with a fake relay, not on real Intel AMT hardware. Physical-phone and live Windows acceptance remain separate.

Application identity and signing certificate are unchanged. This remains a prerelease.

See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md).
