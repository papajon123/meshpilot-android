# RuStore distribution

RuStore receives a signed APK of the `rustore` product flavor. It has the public application ID
`io.github.papajon123.meshcentral` and the signing certificate pinned in `ci/release-identity.json`,
the same identity as the GitHub APK and Google Play. RuStore accepts an APK signed with the
developer's own key, so no signing key is handed to RuStore.

## Why a separate flavor

`rustore` shares the store behaviour of `play` through one Gradle definition: no GitHub update
check, no external installer and no support link. Users who install from RuStore get updates from
RuStore. The flavors differ only in the bundled offline privacy policy: the reviewed policy in
`distribution/google-play/privacy.html` describes "the Google Play distribution", so
`ci/prepare_play_assets.py` generates the RuStore copy with RuStore named instead. The app and its
listing must not link to other app stores; the verifier rejects the known store references listed
below.

## Artifact

Every `vX.Y.Z` tag release builds `assembleRustoreRelease`, verifies it and retains the CI artifact
`rustore-apk`:

- `meshpilot-rustore-X.Y.Z.apk` — the file uploaded to RuStore;
- `rustore-apk-report.json` — verification report;
- `SHA256SUMS` — checksum of the APK.

The RuStore APK is not attached to the GitHub release; the GitHub release keeps the direct APK
with its update check. The artifact is retained for 30 days, so upload it within that window.

## Verify

`ci/verify_store_apk.py` fails closed unless the APK has the expected package, version name and
code, the pinned signing certificate with a v2 signature, `debuggable` and `testOnly` not set,
an explicit `android:allowBackup="false"`, `BuildConfig.FLAVOR` `rustore`,
`EXTERNAL_UPDATES_ENABLED` false, an empty support link and the RuStore privacy policy from
`app/src/rustore/assets`. The report records each of these values.

The store-reference check is a fixed list, not a general link detector: it rejects any APK entry
(DEX, resources, assets) containing `play.google.com`, `market://`, `apps.apple.com`, the words
`Google Play`, or the direct build's support URL. A link to another store written differently, or
built at runtime, would pass it; review new outbound links in the app and the listing by hand.

Before upload, check the downloaded artifact independently (Android Build Tools 35.0.0 and JDK 17):

```text
sha256sum -c SHA256SUMS
python ci/verify_store_apk.py meshpilot-rustore-X.Y.Z.apk --version X.Y.Z --code <versionCode>
```

`versionCode` is in the `release-info.json` of the same GitHub release; the report must match it.
`Android checks` build the unsigned variant on every pull request and run the same check with
`--unsigned`, which skips only the signature checks:

```text
./gradlew assembleRustoreRelease
python ci/verify_store_apk.py app/build/outputs/apk/rustore/release/app-rustore-release-unsigned.apk --unsigned
```

The last device-test shard of each API also runs `PlayDistributionTest` and `PlayPrivacyPolicyTest`
for `rustore`: a remembered update consent from a direct install triggers no check, Settings shows
no support card, and the offline policy names RuStore, not Google Play.

An unsigned or locally built APK is never uploaded.

## Listing sources

- Texts: `distribution/google-play/listing.ru-RU.json` and `listing.en-US.json` (title, short and
  full description). They name no store; keep it that way for RuStore.
- Graphics: `distribution/google-play/assets/` — icon, feature graphic and phone screenshots per
  language, see `assets/README.md`.
- Privacy policy: after **Publish privacy policy** runs on `main`, the RuStore policy is served at
  `https://papajon123.github.io/meshpilot-android/rustore/privacy.html`.
- Contact and website: `distribution/google-play/app-details.json`.

## Update cadence

Upload the RuStore APK from every release. RuStore may block an app whose version is lower than
in other stores, and the GitHub and Google Play builds share the same version code. Moderation
takes up to 7 days, sometimes up to 2 weeks, so submit as soon as the release artifact is verified.
