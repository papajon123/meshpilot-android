# Testing MeshPilot through Google Play

[Русская версия](PLAY_TESTING.ru.md)

Google lets a new app go public only after at least **12 testers have kept it installed for 14 days in a row** in a
closed test. Joining takes two minutes and does not require a MeshCentral server. Feedback is welcome, but simply
keeping the app installed already helps.

## What you need

- An Android phone or tablet with Android 8 or newer.
- The Google account that is signed in to Google Play on that phone. Use the **same account** in every step below.

## Steps

1. **Join the test group:** open <https://groups.google.com/g/meshpilot-testers> and tap **Join group**. If the page
   shows a different account, switch to the one used by Google Play first.
2. **Become a tester:** open <https://play.google.com/apps/testing/io.github.papajon123.meshcentral> and tap
   **Become a tester**. The page must then say **You are a tester**.
3. **Install the app:** on the same page tap **download it on Google Play**, or open
   <https://play.google.com/store/apps/details?id=io.github.papajon123.meshcentral> from the phone.
4. **Keep it installed for 14 days.** Do not leave the test program. Opening the app now and then is enough.

## If something does not work

- **Play search does not find MeshPilot.** That is expected: an app in a closed test is not listed in search. Use the
  links from steps 2 and 3.
- **"Item not found" or the app page does not open right after joining.** Access can take from a few minutes to a few
  hours. Try again later. Check that Google Play on the phone uses the account that joined the group (tap your profile
  picture in Google Play).
- **The link opens on a computer but not on the phone.** On the computer, open the app page from step 3 while signed
  in to the same account, tap **Install** and choose your phone. Play installs it remotely. Clearing the cache of the
  Google Play app (Settings → Apps → Google Play Store → Storage) also helps.
- **The APK from GitHub is already installed.** If Google Play refuses to update it, keep the current installation
  and follow [the steps below](#switching-from-github-to-google-play).
- **Still stuck?** Ask in [Discussions](https://github.com/papajon123/meshpilot-android/discussions) or open an
  [issue](https://github.com/papajon123/meshpilot-android/issues). Never post server addresses or credentials.

## Switching from GitHub to Google Play

1. Check that the account selected in Google Play on your device is the one you used to join the group and that
   the test page says **You are a tester** (steps 1–2). Open the store page from step 3 and check whether it offers
   an update for this device. Google Play needs a higher version code (`versionCode`) to offer an update. Android
   also requires the same app ID and a compatible signing certificate on the APK that Google Play delivers.
   [How app updates work](https://developer.android.com/google/play/app-updates)
2. If there is no compatible update or installation still fails, keep using your current installation. Wait for a
   compatible update or ask for help using the links above. Include your installed version and the error message,
   with any server addresses or credentials removed.

**If you choose to reinstall, uninstalling MeshPilot deletes its local app data.** Before removing it, open
**Settings → Settings backup → Export file** and save the file somewhere you can access after uninstalling.
The export contains HTTPS server profiles, favorites, shortcuts, saved commands and selected preferences.
The optional server access key (`loginKey`) is included only if you select it and password-encrypt the file.
The export excludes saved usernames and passwords (including login-token pairs), sessions, remembered-device
cookies, the app PIN, biometric settings and port-forwarding rules.
See [what the settings backup contains](../SECURITY.md#user-created-settings-backups-and-launcher-surfaces).

### Restore after reinstalling

1. On first launch, enter the HTTPS address of your MeshCentral server and tap **Save address**. On the sign-in
   screen, tap **Continue without signing in**.
2. Open **Settings → Settings backup → Import file** and choose your export. If it is encrypted, enter the backup
   password and tap **Decrypt backup**. Check the profile names and server addresses in the import preview. By
   default, the import skips profiles with an address already in the app, including the one you just saved. If
   you want to restore a profile marked as a duplicate, clear **Skip profiles whose server already exists**.
   This adds all profiles from the file as new entries, including any duplicates.
3. If you also want the app-wide preferences shown in the preview, select **Also replace appearance, screenshot
   protection, auto-lock delay and stylus preferences**. Tap **Add profiles** and check the number added.
   **Added 0 profiles** means that every profile was skipped. To restore a skipped profile, open the export again
   and clear the duplicate checkbox in the preview.
4. Close the backup screen and open **Settings → Server profiles**. Check that the name and address from the preview
   appear in a new row and tap **Use** on that row. The profile you set up in step 1 stays **Active** until you switch,
   even if it has the same address. Sign in again with your MeshCentral credentials and complete two-factor
   authentication if required. If asked to approve an imported server certificate key, verify it before approving.
   Set up **Remember this device**, your app PIN, biometrics and port-forwarding rules again if you used them.

## Feedback

Tell what works and what does not with the
[device report form](https://github.com/papajon123/meshpilot-android/issues/new?template=device_report.yml), or
write to the group <meshpilot-testers@googlegroups.com>.
