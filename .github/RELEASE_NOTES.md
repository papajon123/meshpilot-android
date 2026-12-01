## MeshPilot 0.14.0

MeshPilot is an independent Android client for MeshCentral servers.

- **Intel AMT remote desktop:** for a computer whose MeshCentral server reports Intel AMT, the device now has an **Intel AMT** tab next to Desktop. It opens the computer's screen with mouse and keyboard through the server, as the web panel's hardware KVM does, including BIOS and boot screens and computers with no running agent. The server connects over CIRA or the local network and signs in to Intel AMT with the account it stores: no extra ports, Android permissions or Intel AMT passwords on the phone. When Intel AMT cannot be used, the tab says why: no rights, not activated, no KVM, no credentials on the server or not connected.
- **Intel AMT power actions:** power on, power off, reset and reset to BIOS through Intel AMT appear in the device's power menu when the server's Intel AMT manager runs. The server does not report the result, so the app shows the request as sent and unconfirmed.
- **Lost access ends the Intel AMT session:** when the server reports the computer removed or refuses the sign-in, an open Intel AMT desktop closes at once with the reason. Other access changes during a session apply only after the device list is re-read; see the known limitations ([#58](https://github.com/papajon123/meshpilot-android/issues/58)).

**What was verified:** Intel AMT support was checked against the upstream MeshCentral 1.3.2 source and a fake Intel AMT relay. It has **not** been tested on a real Intel AMT device yet; CIRA and local-network routes, TLS, firmware versions, BIOS screens, keyboard layouts and power actions still need acceptance on hardware.

**Not supported yet:** Intel AMT in Client Control Mode that asks for a user-consent code shown on the remote screen; the session ends with an explanation ([#51](https://github.com/papajon123/meshpilot-android/issues/51)). Serial-over-LAN ([#49](https://github.com/papajon123/meshpilot-android/issues/49)) and IDE redirection ([#50](https://github.com/papajon123/meshpilot-android/issues/50)) are not included and remain web-panel features.

**If you have a computer with Intel AMT,** please tell us how it works, whether it connects or fails: [open an issue](https://github.com/papajon123/meshpilot-android/issues/new/choose) with the MeshCentral version, the Intel AMT mode (Admin or Client Control Mode), the connection route (CIRA or local network) and what you saw. Do not include server addresses, account names or remote screen content.

Application identity and signing certificate are unchanged. This remains a prerelease; physical-phone and Windows acceptance are tracked separately. MeshPilot is not in RuStore yet.

See the [changelog](https://github.com/papajon123/meshpilot-android/blob/main/CHANGELOG.md) and [known limitations](https://github.com/papajon123/meshpilot-android/blob/main/docs/KNOWN_LIMITATIONS.md#intel-amt).
