# Validation

## On-demand MeshCentral live acceptance (#34)

In GitHub Actions, select **Live MeshCentral acceptance**, choose **Run workflow** and select
a pinned MeshCentral version (`1.3.1`, **`1.3.2`** by default, or `1.3.3`) and a suite (default `ordinary`). This optional workflow is not a PR or release
requirement. It creates a fresh GitHub-hosted Linux stand for each run, using only synthetic
accounts, a local agent and SSH/SFTP, and an API 35 debug emulator. No production endpoints,
repository secrets or signing configuration are used.

The runner checks the npm archive against the reviewed SHA-512 before installation,
then compares the installed package version and lockfile integrity. It uses the npm
distribution with `minifycore: false` (plain `agents/meshcore.js` and `modules_meshcore`).
The [stale minified files in 1.3.3](https://github.com/Ylianst/MeshCentral/issues/8577)
are outside this test. The Agent binary comes from the package manifest and must
match its SHA-384. For 1.3.3, record both its release tag and the online node's
reported version and core identifier. A reported version of zero is a value,
not a substitute for the release tag.

For [#183](https://github.com/papajon123/meshpilot-android/issues/183), record the
revision of each suite separately. To isolate desktop input on 1.3.3, select
only `clipboard-x11`. After the four clipboard cases the same LightDM session,
display and Linux Agent serve all input trials.

1. Local XTEST types into a dedicated entry. The final value and both event
   counts must match. Destroy this entry and start each subsequent trial with
   a new empty, focused entry and an independent one-shot signal.
2. Compare the owner using MeshCentral and MeshPilot in pairs. `desktop` sends
   ASCII as Unicode key events, `unicode` sends non-ASCII
   BMP characters, and `keys` sends ordinary key down/up pairs separately.
   The reference runs the pinned npm package's unmodified web desktop and
   relay scripts under Node with a minimal canvas adapter. It waits for a
   tile before calling `SendStringUnicode` or `SendKeyMsgKC`. It does not
   render the image or automate the web interface. MeshPilot must decode the
   red/blue pattern before sending each input. After the tile or frame, each
   client asks the session to verify that the entry is still empty and focused.
   MeshPilot keeps its original markers. The reference uses different text of
   the same length and character classes so late input cannot satisfy its peer.
3. Keep each connection open for up to eight seconds for a focused exact match.
   Independently read the entry after the client exits and a one-second drain.
   A timeout, mismatch, focus loss, reconnect, failed control or nonzero test
   status fails the trial even when the final entry matches. Continue
   subsequent trials after a completed negative result. Report only fixed
   outcomes and entry-local press, release and focus counts. Initial focus
   acquisition precedes counting. Setup events such as modifier releases can
   contribute to the remote totals.

The clipboard criteria below still apply. Windows, the slim package and
minified cores remain outside this comparison.

For `ordinary`, the job summary and `live-acceptance-report` JSON artifact give the actual server, agent and
emulator/WebView versions, and the outcome of each of the nine ordinary acceptance cases in
`LiveSessionAcceptanceTest` and `LiveWorkspaceAcceptanceTest`. All nine must finish and pass;
missing, skipped, duplicate, incomplete or failed cases fail the job. Preparation failures also
fail the job, and tests not reached are explicitly marked not run. Raw logs and temporary
credentials are not uploaded. The ordinary SFTP byte-transfer case is included; the separate
`SftpLiveAcceptanceTest` filesystem denial/hazard scenarios, limited server rights and 2FA
are outside the ordinary suite. Physical devices and live Windows hosts remain unverified.

For [#89](https://github.com/papajon123/meshpilot-android/issues/89), the two upload safety
cases use the queued controller API with a content URI and different original and copy bytes.
On both Linux Agent and SFTP the open connection must return `files_exists` for the original
and verify a 49,159-byte upload under a new name. The independent terminal waits for shell
output and a successful command marker before either interruption test begins. SFTP holds
the first real `uploadack` (16,380 bytes sent). Linux Agent holds the second (32,760 bytes
sent) because a buffered writer can retain the tail of the first block. Both pauses leave
at least one full block unsent. Within ten seconds the terminal must independently read
all 16,380 bytes of block one and compare every visible byte against the expected prefix.
A short, incorrect or oversized prefix fails. The test only interrupts a busy, connected
transfer within 15 seconds of sending the held block, before the controller's 30-second
idle deadline. Only an explicit test close can satisfy the disconnect check.

Each disk probe also checks the exact size and SHA-256 of the original and, once uploaded,
the completed copy. The report requires all four before/after pairs and directory cleanup.
The after sample records absence or a verified prefix, which may grow when a writer closes.
Deletion can be asynchronous. The structured probes contain fixed codes and bounded sizes
(49,160 means at least that many bytes). Command text, paths, file hashes and terminal output
stay out of the report. Cleanup is registered before directory creation. A fresh terminal
checks the private ownership marker before unlinking listed files and verifying directory
removal, even if the original command reply was lost. Unexpected entries fail cleanup.
This does not test replacement, concurrent writers, physical network loss or atomic creation.

Select **access** on 1.3.2 for eight separate `LiveAccessAcceptanceTest` cases instead.
The same report rules apply. This exercises the Android client, controllers and action gates,
without driving the screens. The runner allows ten minutes for the class and each scenario has
a 75-second deadline after bootstrap.

- A view-only account requests the process and service lists, reads the clipboard and sends
  synthetic text. A timeout or generic refusal cannot establish a permission explanation.
- The Message gate must be closed for that account. A second account with only View and
  Chat/Notify requests a notification. The test checks server acknowledgement, not delivery.
- Two other view-only accounts enroll separate authenticators through MeshCentral. Each
  starts with a password challenge and completes TOTP sign-in. A new client reopens the same
  profile vault and signs in with the password alone. Only the remembered case should skip
  the challenge. Both use the fixture server's pinned public key. The authenticator seeds stay
  on the disposable runner.

If the initial Workspace readiness wait times out or starting a saved sign-in returns false,
the safe report includes the saved sign-in call's result, elapsed time, and five observed
conditions. A true return from the call does not confirm that the request reached the server.
For a timeout, each condition has its last value collected inside the wait and its first
elapsed time observed true. Unobserved values are unknown. The report does not reread state
after a timeout. It only reports client state across the wait. The client's sign-in
requirement can stay cleared through an automatic reconnect, and StateFlow can conflate
socket transitions, so sign-in for an individual socket is unknown. A stale list can still
contain both expected devices. Presence and snapshot freshness are reported separately.

### Clipboard comparison

Select **clipboard-x11** explicitly with MeshCentral **1.3.2** or **1.3.3** on the disposable
Ubuntu runner. This suite uses Android API 35 and a manifest-verified foreground
Linux Agent. The server and Agent share a network namespace with only loopback.
Only the local TLS proxy and bootstrap listen on host loopback. No SSH fixture
is started. The job summary contains fixed outcomes and synthetic event counts. No raw artifact
is uploaded.

The control runs first without a display or login. LightDM then starts Xorg
with a dummy video driver, Openbox and the same Agent under the same locked
test user. Each graphical row requires an active local X11 user session in
logind, the Agent in its session scope and an exact nonempty xclip seed.
Each of the four cases checks the account, node and rights, then makes one
read and one write with distinct synthetic values and the client's 15-second
deadlines. The session reads CLIPBOARD again with xclip as soon as the Android
case exits. There is no second network read or delayed retry.

The job requires both graphical reads to match, an acknowledged owner write
with exact independent readback, and an explicit permission denial with the
original value intact for the viewer. A generic rejection, silence, missing
data, an empty reply or an unchanged acknowledged write cannot satisfy those
conditions. The [local write restriction](PROTOCOL.md#local-clipboard-write-restriction)
is reported as `local-restricted` only when the client refuses to start the write
and returns its specific local restriction. This cannot satisfy the graphical
or headless checks. The viewer comparison still requires a sent request and
an explicit denial.
Headless results have no independent readback. A generic `failed` result for
either control operation fails the comparison.

Android reports the read before checking readiness for the write, then reports
the write separately. The summary retains each known outcome even on adb
failure or loss of the X11 session. `unknown` means no valid result arrived,
`unavailable` marks a missing prerequisite or independent observation, and
`skipped` marks an operation or case that was never started. An incomplete
case cannot pass. The next case requires a confirmed end to instrumentation
and a fresh control or X11 readiness check. An adb error, timeout or lost
session stops further requests. Cleanup removes only X11 entries still
linked to the files created by this run.

The [first API 35 attempt](https://github.com/papajon123/meshpilot-android/actions/runs/50558473093)
at `221de1f` reached the online Agent but stopped on incomplete Android
instrumentation for the headless viewer. No clipboard outcome or graphical
login was verified. In the [comparison after #173](https://github.com/papajon123/meshpilot-android/issues/160#issuecomment-7973029547)
both viewer writes reported `failed`. That result cannot identify where the
write stopped. The [1.3.2 comparison after #179](https://github.com/papajon123/meshpilot-android/issues/160#issuecomment-7974685502)
confirmed two local viewer stops, two headless read timeouts, both X11 reads and the
owner's X11 write. The headless owner acknowledgement had no independent readback.

#### Earlier Xvfb comparison

A single isolated [#160](https://github.com/papajon123/meshpilot-android/issues/160)
comparison used MeshCentral 1.3.2 and its manifest-verified Linux x86-64 Agent
(`legacy-1.2.6`, foreground). Two synthetic accounts used the same online node.
The API 35 emulator could not authorize ADB before installation, so this comparison used
the control WebSocket directly with MeshPilot’s message shapes (tag, no `responseid`).
It was separate from the earlier Android acceptance run.

For each row, check the account rights and send one `getclip` and one `setclip`, each
with a 15-second deadline. On a private Xvfb display, first set and verify a distinct
nonempty X11 CLIPBOARD value with `xclip`. Write a different value and compare with
`xclip` immediately after acknowledgement or timeout. For the control, stop Xvfb and
restart the same Agent without `DISPLAY`. No second network read or delayed check.

| Session | Rights | Read | Write | Independent X11 readback |
| --- | --- | --- | --- | --- |
| Xvfb | View only (256) | No reply | Unconfirmed | Original value |
| Xvfb | Full | No reply | Acknowledged | Original value |
| No display | View only (256) | No reply | Unconfirmed | Unavailable |
| No display | Full | No reply | Acknowledged | Unavailable |

No read returned the seeded text. Even the acknowledged X11 write had no verified
change at the time of inspection. No response explicitly reported missing rights or
an unsupported operation. The [1.3.2 routing checks](PROTOCOL.md#3-clipboard-over-the-control-channel)
restrict view-only writes, but silence alone does not explain an individual failure.
A logged-in desktop session, service mode, Windows and a successful live round trip
remain unverified. Xvfb provided an X11 clipboard without a desktop login.

`ClipboardResponseTest` separately drives the Android client with synthetic WebSocket
replies and silence. A read needs successful status and non-null text. An explicit
empty string counts as zero characters, while missing data fails. The suite also
checks exact text, explicit rejection, both timeouts and write acknowledgement.

## Intel AMT remote desktop — 2026-11-30

Scope: GitHub issue #29, the development branch before any release.

- **Protocol audit.** Upstream MeshCentral 1.3.2 (`0befd04`) web-panel and server source, summarised in
  [PROTOCOL.md](PROTOCOL.md#intel-amt-remote-desktop-meshcentral-132).
- **JVM tests** (`mesh/amt/*`): the redirection handshake byte for byte, including the digest response
  checked against an independently computed MD5, the recording marker, fragmentation, refusal, missing
  digest and rejected account; the RFB negotiation, RAW and Intel AMT ZRLE (stored and continuous
  raw-deflate tiles, every subencoding), DesktopSize, clipping and bounds; availability rules, URL,
  keysym mapping and Intel AMT power action types.
- **Fake relay.** `AmtKvmConnectionTest` runs a real OkHttp WebSocket against a MockWebServer that
  plays MeshCentral's `webrelay.ashx?p=2` with Intel AMT behind it: query parameters, the complete
  handshake, RFB negotiation, two frames, a screen-size change, input, the negotiation deadline, a
  refusal swallowed by the server's interceptor (zero bytes, then a closed relay), a transport failure
  during sign-in that must not read as rejected credentials, a rejected account, a refused session and
  a close that races socket creation.
- **Android session on the JVM.** `AmtDesktopSessionTest` drives `AmtDesktopSession` with fake
  WebSockets and a surface that enforces `Bitmap.setPixels` bounds: full rights in a view-only domain,
  a grant restricted during the session, retry with revoked credentials, both frame buffers freed,
  two shrinking screen-size changes in one message, an oversized screen, a terminal refusal published
  as a generation-tagged failure event, a dropped desktop kept for Retry, revoked Intel AMT or desktop
  access ending a running session, a rejected server certificate before the relay opens (reported to
  the trust handler, not retried), network loss, Close during the automatic TLS retry and late
  callbacks after switching transports. Each of these tests was checked to fail when its fix is
  reverted. `AmtSlotReleaseTest` checks the generation filter the workspace uses; the workspace's
  removal of the session and the shown reason are verified by code review only, not by a UI test.
- **UI tests.** `IntelAmtEntryTest` (instrumented): the entry exists only for Intel AMT devices, opens
  when available, and each unavailable state shows its reason.
- **Real hardware: not checked.** Verified on a fake relay only; no real Intel AMT device was
  available. CIRA and local-network routes, TLS, firmware versions, BIOS and boot screens, Client
  Control Mode consent, keyboard layouts, a second viewer and power actions still need a real Intel
  AMT device.

## 0.9.9

The complete 0.9.8 GitHub device suite caught a localized phone-inspector test that replaced LocalContext without retaining ActivityResultRegistryOwner. The failing case was reproduced locally before the one-line fixture fix. Production localization does not replace LocalContext this way. Version 0.9.8 has no GitHub APK; its tag is preserved, and this candidate uses 0.9.9 / 33.

Both candidate builds, JVM tests and lint passed. PhoneUiTest, DeviceInfoExportTest and DeviceInfoSaveFlowTest passed together: 26 tests on API 26 and 26 on API 35, in each application. The remaining failures in the full 0.9.8 runs were the same localized fixture on both APIs; transient authentication/PiP cases passed the existing one-time retry.

## 0.9.8

- `testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest` passed: 877 JVM tests, no failures.
- Focused instrumentation on API 35: 45 passed; API 26: 42 passed. Includes desktop inputs, Details, clipboard readback, text export through the activity-result/ContentResolver path, saved-file readback, cancellation, snapshot changes and stream-close errors.
- The trackpad regression test failed before the fix (remote y stopped at 300 of 400), then passed including reverse movement and clicks at the cursor position. Geometry tests cover four edges, fractional motion, letterboxing and preservation of manual panning.
- Reviewed screenshots of compact actions and text at 200% size. Translation checks passed for all 23 locales.
- Physical phones, a live remote desktop and cloud document-provider interfaces were not tested for this candidate. Tests inject the document-picker result; they do not claim an end-to-end check of every file picker.

## 0.7.3

[#10](https://github.com/papajon123/meshpilot-android/issues/10): on a server that requires a
second factor, sign-in showed the verification-code step, but the button stayed in "Signing in…" and
the screen kept refreshing with "Connection to the server was lost". MeshCentral answers a password-only `x-meshauth` header with a `tokenrequired`
close message and `ws.close()`, an empty close frame. OkHttp reports it as 1005; the client echoed
that reserved code, the resulting exception cleared the rejection and an endless reconnect followed.
A wrong password looped the same way. See [PROTOCOL.md](PROTOCOL.md).

- A local MeshCentral 1.3.1 test instance with an authenticator (TOTP) test account reproduced the
  loop with the 0.7.2 client code on an Android 16 / API 36.1 emulator. With the fix, the code step
  stayed stable and a current TOTP code signed in. A raw probe confirmed the server frames: a
  `tokenrequired` text frame followed by a close frame without a status code.
- `TwoFactorSignInTest` replays those frames over a socket fixture. On the 0.7.2 client code three
  of its four cases failed (three connections within 2.5 seconds instead of one); all four pass.
- Local checks: translation check, 21 CI script tests, 250 JVM tests, lint and debug build passed.
  The instrumented suite on the API 36.1 emulator: 135 passed, 13 skipped opt-in/gallery cases,
  no failures.
- Not verified: a physical phone, e-mail/SMS/push code delivery and a third-party server.

## 0.7.1

The public 0.7.0 signing job was blocked by its API 35 checks: a test assumed both virtualized rows were visible. A separate compact-screen reproduction exposed fixed controls consuming the list viewport. Version 0.7.1 fixes the layout and checks each row after scrolling. The original 0.7.0 source tag remains unchanged; no public APK was released for it.

Current feature, test and platform limits: [ROADMAP_IMPLEMENTATION.md](ROADMAP_IMPLEMENTATION.md). The records below are historical and retain their original versions.


## Current status

This is a preliminary release. Physical phones, Windows Agent tools, third-party servers and live
restrictive-right/consent flows have not been accepted for 0.5.1.

## 0.5.1 local acceptance — 2026-10-21

Source: the 0.5.1 / versionCode 10 changes after `3c5086d`; the final revision and APK metadata are
recorded by the release tag and `release-info.json`. These results are not evidence for the older
published 0.4.0 APK.

- **170 JVM tests passed**, no failures or errors.
- On the final dedicated Android 15 / API 35 emulator with WebView 124.0.6367.219,
  **66 regular Android tests passed**, with seven expected skips (six opt-in live cases and the
  legacy-WebView-only case), no failures. All **six live cases** were then functionally confirmed:
  four real Agent/SSH/files/SFTP controller tests and two real Activity/navigation/SAF tests.
  One live navigation case initially failed in the local HTTP fixture bootstrap, before opening
  the Activity; the other five passed. After checking the fixture's status, body length and schema,
  the isolated navigation case passed. This is evidence across two live runs, not a claim that the
  first six-case run was entirely green; the one bootstrap `ProtocolException` remains unexplained.
- The live UI test verifies the same session and previous output after Activity recreation, no
  command replay, actual visible header/terminal pixels and a real `ACTION_CREATE_DOCUMENT` save
  followed by a byte/hash check. A reproduced blank-rendering defect was fixed with an independently
  clipped native host and parent-specific release of the retained WebView.
- Five renderer tests cover ANSI/split UTF-8, OSC clipboard isolation, direct/composing CJK input,
  both native IME-key and system-key delivery, selection/copy, disconnect rejection and detach/reattach.
  The focused xterm helper's `opacity:0` was reproduced as the cause of dropped native key events on
  WebView 124. Keeping its original geometry at opacity 1 with transparent paint fixed both paths;
  the helper remains invisible and does not intercept touches. Vendor assets are unmodified.
  Synthetic system keys are not evidence for a physical or Bluetooth keyboard.
- Both file adapters have checks for failed/cancelled transfers and unconfirmed remote mutations;
  the real fixture exercised Linux Agent and server-mediated SFTP. Mock tests are not live server
  acceptance of every failure mode.
- Translation validation: **23 locale variants, 529 translated strings each**. Machine translation
  has not received native-speaker review in all languages.
- Debug assembly and Android Lint passed; final CI reports retain exact warning counts.

Live server: **npm MeshCentral 1.2.5** in owned isolated containers, with no host filesystem mounts.
The source audit at `60cea8731f88b91a09704ff9a00dab4992a98ef1` has package version 1.2.6; npm 1.2.6 was
unavailable, so no live 1.2.6 compatibility is claimed. No production account or computer was used.

The additional WebView compatibility test records the actual provider version. The five successful
renderer scenarios may be skipped only on Android below API 35 with a known Chromium major below 80;
then a separate real-provider test must show the localized update instruction within 20 seconds.
Unknown provider versions do not permit a skip. Chromium 80 is a syntax floor, not a tested minimum.
Earlier candidate checks, before the final opacity fix, ran on these providers:

| Environment | Passed | Skipped | Provider and scope |
| --- | ---: | ---: | --- |
| API 26 / Android 8 | 62 | 10 | Chrome 69.0.3497.100; the old-provider update instruction passed in 3.487 seconds. Four incompatible renderer scenarios and six opt-in live-fixture cases were skipped. |
| API 35 / Android 15 | 65 | 7 | WebView 124.0.6367.219; all four renderer scenarios passed. The legacy-only case and six opt-in live-fixture cases were skipped. |

Those individual device runs had no test failures, but a later v0.5.0 candidate run reproduced the
terminal-key defect and stopped signing. The v0.5.0 tag remains unchanged and no APK was published
for it. The earlier API 36.1 run had 71 passing tests; it is not validation of the later CSS change.
The first CI run also exposed a post-test shell-status collection error, fixed by
`ci/run-device-tests.sh`. The final [0.5.1 release workflow](https://github.com/papajon123/meshcentral-android/actions/runs/39613502450)
passed its build, API 26 and API 35 jobs before signing.

### Published artifact

The CI-produced 0.5.1 APK was independently checked for package/version, signer, release manifest
flags and SHA-256. Updating the signed 0.4.0 APK to it and launching it on the dedicated API 35 emulator
succeeded. The GitHub release hosts the 12,218,131-byte artifact:
`804c90c962c1968c841c4d723747cef1304ec8e984d0ff75ad16652632b296c6`.
This is not admission to the official F-Droid catalogue.

## 0.5.3 Android IME correction

The 0.5.2 release run stopped signing after API 35 exposed a direct-input race: Android emitted
`keydown(229)`, `beforeinput(insertText)`, `input(insertText)`, `keyup(229)`, but no relay input.
The native editor, window focus and controller were ready. The independent main-branch run passed,
so a successful retry alone would not establish a fix. The immutable 0.5.2 source tag remains;
no 0.5.2 APK was published.

The adapter now owns non-composition processing-key events through xterm's public custom-key hook,
and forwards their actual input event rather than racing xterm's zero-delay textarea comparison.
Ordinary keys and composition remain handled by xterm. A deterministic regression fails against
the old JavaScript and passes with the correction. It covers input without 229, both timer orderings,
repeated identical characters and a single native deletion; the real InputConnection checks remain.

On the dedicated API 35 / WebView 124.0.6367.219 emulator, **six renderer checks passed** with one
legacy-provider skip. The full suite passed **67 tests**, with eight expected skips: six opt-in live
cases, the opt-in gallery and the legacy-provider-only case. The APK's JavaScript bytes matched the
reviewed source. The existing limitations for non-composition IME replacement and multi-character
deletion are documented in [known limitations](KNOWN_LIMITATIONS.md); arbitrary remote-line editing
is not claimed. Transport code is unchanged; the 0.5.1 live-server evidence was not rerun for this fix.

## 0.5.2 source candidate: presentation and delivery

This candidate's application runtime was unchanged from 0.5.1. The opt-in international gallery passed on API 35:
nine screenshots of real production Composables with fictional data, in English, Simplified Chinese
and Russian. It checks actual pixels and text bounds, not only Compose semantics. Three additional
setup screenshots were captured from the signed 0.5.1 APK with Android per-app language settings.
The three READMEs were rendered with GitHub's Markdown API and passed **48 browser checks** at
1366, 390 and 320 pixel widths, with no reported serious accessibility, reflow or console violations.
The visual sheets were inspected. This verifies the local preview of GitHub-rendered Markdown;
dynamic badges reflect their external providers and can be cached.
The 0.5.2 release-snapshot tests (historical; that bridge is retired) used local Git repositories
to verify that private development history was not transferred and that conflicting tags and
invalid source trees were rejected. See [the GitLab reserve notes](GITLAB_RELEASES.md) for the
current repository roles.

## Earlier readability and product review — 2026-10-21

These results apply to the local follow-up changes after commit `3c5086d`, not to the published
0.4.0 APK. That earlier stage did not change the version/signing identity or publish a new APK.

- JVM: **111 tests passed**. Added tests cover the desktop-denial bit, administrator rights and
  compatibility when the server omits rights metadata.
- Instrumented suite on the dedicated Android 16/API 36.1 emulator: **33 tests passed**.
  The four new adaptive tests failed before the UI fixes, then passed with the full existing suite.
- Debug assembly and Android Lint passed: **0 errors, 28 warnings, 6 informational findings**.
- Translation validation still passes for all **23 locale variants / 389 translated strings**.
- GitHub-rendered English/Russian README previews passed **28 browser checks**, with no reported
  overflow, serious accessibility violations or console errors at 1366/390/320-pixel widths.
  This is a local preview shell around the GitHub Markdown API output, not the live GitHub page.
- The lead and an independent reviewer inspected native screenshots and both README contact sheets.
  The Arabic selected-tab label, all three 2FA actions and the German landscape Save action are
  readable in the inspected cases.

`AdaptiveLayoutTest.kt` uses bounded Compose viewports with synthetic density/font settings and
consumed system insets. It verifies rendered glyph bounds, visible actions and callbacks; it does
not recreate the Activity, test physical rotation or prove persistence of edited settings. The
onboarding checks use a reserved example endpoint and never contact a live server. Screenshot
status-bar overlap belongs to this test harness. Physical-device acceptance, TalkBack, real IME
composition across locales, desktop toolbar coverage and all screen/locale combinations remain open.
Password and 2FA input currently reset on Activity recreation; storing these in a saved Bundle is
not proposed as a workaround.

The two-round product/protocol council and delivery gates are recorded in [ROADMAP.md](ROADMAP.md)
and [ROADMAP.ru.md](ROADMAP.ru.md). Terminal, SSH, SFTP and file management were not part of that earlier review stage; their later acceptance is recorded above.

## Version 0.4.0 localization verification — 2026-10-21

| Check | Result |
| --- | --- |
| Translation catalogs | 23 locale variants, 389 translated strings each, one shared application name; exact locale set and format placeholders verified |
| Translation checker tests | 3 passed |
| JVM unit tests | 108 passed, no failures |
| Instrumented tests on a dedicated Android 16 / API 36.1 emulator | 29 passed, no failures |
| Debug and signed release assembly, debug/release lint | Passed; debug lint: 0 errors, 28 warnings, 6 informational findings |
| APK package, version 0.4.0/code 8, pinned certificate, v2 signature and safety flags | Passed with `ci/verify_apk.py` |
| Real Android system-language selection | Russian and Simplified Chinese followed system language; unsupported Dutch fell back to English |
| Android per-app language | Arabic app override rendered correctly with an English system; original emulator language restored afterward |
| Rendered setup action | All 23 locales: action reachable and glyph bounds not clipped; screenshots inspected for English, Russian, both Chinese scripts, Arabic, German, Hindi and Tamil |
| Pending feedback after language change | Setup validation, Settings error, PIN error and runtime messages tested; no repeated action required |
| Gitleaks 8.30.1 on the working tree | No findings |

The additional tests are in `localization/LocaleResourcesTest.kt`, `LocalizedScreensTest.kt`,
and `LocaleFeedbackTest.kt`. They cover both Chinese scripts, RTL direction, supported-language
fallback, formatted resource resolution and visible feedback changing from English to Russian.
The platform checks also launched the actual application with system and per-app language settings.

Translations were produced with DeepSeek. Technical checks and selected visual inspection do not
replace proofreading by native speakers of all 22 languages. Complete live remote-desktop workflows,
biometrics and every dialog in every locale remain outside this validation. The release workflow
reruns the checks and instrumented tests on API 26 and API 35 before creating a signed draft APK.
The final workflow and APK metadata are attached or linked from the GitHub release.

## Version 0.3.0 historical verification

Local verification on 2026-10-21, for the application source in this public release:

| Check | Result |
| --- | --- |
| JVM unit tests | 108 passed, no failures |
| Instrumented tests on a dedicated Android 16 / API 36.1 emulator | 21 passed, no failures |
| Debug and signed release assembly | Passed |
| Android Lint (debug) | No errors; 18 warnings and 6 informational findings |
| APK identity, release version, certificate, v2 signature, debug/test flags | Passed with `ci/verify_apk.py` |
| Gitleaks 8.30.1 on the initial public history | No findings; private project history was not imported |
| Signed APK installation and first-launch screenshots | Passed on the dedicated emulator; only a reserved example endpoint was entered |

The tests include rejection of cross-endpoint saved credentials, prevention of credential-bearing
HTTP redirects, clearing typed sign-in fields after a server change, empty first-launch setup,
connection recovery, desktop controls and keyboard input. The Android test libraries were updated
to Espresso 3.7.0 / AndroidX Test JUnit 1.3.0 after the previous test runtime failed on Android 16.
These results do not establish live remote-desktop compatibility with arbitrary MeshCentral servers.

Earlier internal builds were exercised against a local MeshCentral 1.2.5 test instance. That historical
evidence is not counted as acceptance of this public build. GitHub Actions results and the final APK
hash are linked from the release; `release-info.json` contains the published APK metadata.

## Automated checks

Requirements: JDK 17, Android SDK platform 36, build-tools 35.0.0.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Windows PowerShell uses `.\gradlew.bat` with the same tasks. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Expected result: the build completes, JVM unit tests pass, and lint reports no new errors. The exact task output and test counts are recorded by the maintainer for the tagged revision.

### What the JVM tests cover

- Control-message parsing: `serverinfo`, `userinfo`, `meshes`, `nodes`, `authcookie`, events, two-factor challenges, clipboard replies, routing failures, and malformed input.
- KVM framing: tiles, copy rectangles, screen size, displays, geometry, key state, cursor, input lock, truncated frames, fragments, several commands in one frame, jumbo wrappers, and corrupt lengths.
- Captured KVM frames from a test agent session, stored as protocol bytes without a real desktop image.
- Input encoding: compression, pause, refresh, input lock, display selection, touch initialisation, keys, Unicode text, Ctrl+Alt+Del, and mouse packets.
- `x-meshauth` construction, two-factor request tokens, and close-message classification.
- Relay URL and tunnel-request construction, including the node-id match.
- Viewport mapping, zoom, pan clamping, and letterbox hit testing.

## Instrumented checks

```bash
./gradlew connectedDebugAndroidTest
```

Run this only on a dedicated emulator or test device that contains no personal data. Use a local MeshCentral test instance and reserved example domains such as `https://meshcentral.example.com/`; use synthetic computer names, never a production account or a third-party server.

The instrumented suite covers connection recovery, desktop resume, session controls and canvas behaviour, and native keyboard/IME forwarding. Results for the 0.3.0 revision are recorded by the maintainer.

### Download cleanup after a content mismatch (#155)

`FilesReviewTest` saves `remote.bin` as `local.bin` using the debug document provider. On first
readback, the provider flips one bit in the first byte without changing the length. The tests
check the failed row, its message, the remaining documents and the open session for each outcome
(deleted, marked `.partial`, or retained under the local name). The unchanged control must succeed
with the original bytes. A blank or missing display name must produce a warning without a file
name. A stream that throws on close must preserve the warning after a mismatch and report an
access error after a match. A read error before comparison must also report an access error.
These cases use a synthetic relay and provider.

## Manual checklist

These steps need a test MeshCentral instance you control and a test computer with a Windows Mesh Agent. They are not automated because they need credentials and a controlled desktop.

- [ ] Build the release variant with the maintainer's signing configuration; record the APK SHA-256 and `versionCode`.
- [ ] Install it on a dedicated emulator or test phone; confirm the app starts and the version matches the release.
- [ ] First launch: confirm the server field is empty; entering `http://…` is rejected in a release build; a valid `https://…` URL is accepted.
- [ ] Sign in with a **test** account; verify a rejected password shows the server's reason, and that a required two-factor code can be entered or requested by the offered channel.
- [ ] Device list: verify groups, online/offline state, search, favourites, per-group rights, and the reason shown for offline or non-agent computers.
- [ ] Open a native desktop on an online Mesh Agent; verify the first frame, latency display, reconnect, and clean close.
- [ ] Multi-monitor: switch between displays and the combined view; verify that the canvas redraws and the label follows the stream.
- [ ] Pointer: tap, long press, double tap, drag, two-finger scroll, and pinch zoom; confirm clicks land at the touched point and taps in the letterbox do nothing.
- [ ] Keyboard: on-screen keys, modifiers, shortcuts, Backspace/arrows/Enter, and Unicode text; confirm the remote window receives the expected input.
- [ ] Clipboard: copy text on the test computer, fetch it in the app, send text back, and confirm an exact round trip. Verify the read timeout message separately from a valid empty reply.
- [ ] View-only account: verify the session opens but no input is sent.
- [ ] App lock: set a PIN, background and foreground the app, unlock with PIN; on Android 9+ verify biometric unlock; on Android 8 verify the unavailable message and PIN fallback.
- [ ] Screenshot blocking: confirm screenshots and the recent-apps preview are blocked only when the setting is on.
- [ ] Data clearing: remove the saved sign-in and confirm the session and WebView data are gone.
- [ ] Update path: confirm a locally built APK with a different key is rejected over the release APK; confirm the same signed build with a higher `versionCode` installs.
- [ ] Crash scan: `adb logcat -b crash` and a filtered `adb logcat` show no `FATAL` or `ANR` for `io.github.papajon123.meshcentral`.
- [ ] Log hygiene: inspect debug logs and confirm no credentials, cookies, PINs, tokens, relay identifiers, or clipboard contents appear.

## Earlier internal verification

The protocol path was checked against a local MeshCentral 1.2.5 instance with a real Windows Mesh Agent, using a standalone test client independent of the Android UI:

- `x-meshauth` control-channel authentication and `serverinfo`/`userinfo`/`meshes`/`nodes`/`authcookie`.
- Tunnel request, relay open, text `c`, protocol text `2`, and the initialisation batch.
- Screen-size and display-list commands, tiles including a jumbo-wrapped tile, key state, cursor, and display geometry.
- RTT echo, mouse input, clean close, and a `setclip`/`getclip` text round trip.

The Android UI was exercised on an emulator for onboarding, sign-in, the device list, session controls, keyboard and text sheets, clipboard sheets, settings, and the lock screen.

These runs show that the protocol and UI paths worked in earlier builds. They are not evidence for the 0.3.0 build and are not reproduced with per-run screenshots or exact counts here.

## Evidence rules

- Never commit screenshots of a real desktop, a real server name, an account name, or a session cookie.
- Prefer synthetic device data and a test server; redact host names and addresses from logs.
- Record the command, revision, device or emulator, Android version, server version, and result for each release-gate check.
- Do not write a result that was not observed. “Not run” is a valid status.

## Release record (maintainer)

The maintainer adds the following before tagging the release:

- Git revision and `versionCode`/`versionName` of the tested build.
- Exact `testDebugUnitTest`, `lintDebug`, `assembleDebug`, and `connectedDebugAndroidTest` results and counts.
- Emulator/device model and Android version; MeshCentral server version.
- APK SHA-256, signing-certificate fingerprint, and package name.
- Any check that remained “not run” and why.
