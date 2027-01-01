# Google Voice Relay Patches for Morphe

Relay-only Morphe patches for **Google Voice** (`com.google.android.apps.googlevoice`) targeting **Morphe MicroG 8.0.2+** (`app.morphe.android.gms`), designed to work with an external **MacroDroid + Shizuku** incoming-call wake script.

Installs side-by-side as `app.morphe.googlevoice.relay` (configurable via `packageName`, keeping the default `"Voice"` launcher label) with **zero** background daemons, watchdogs, wake locks, polling loops, or `NotificationListenerService`.

## Add to Morphe Manager

Add this patch source: `https://github.com/deltaxsingh/Voice-Patches-Relay`

*(If the repository is private, download the `.mpp` bundle from **Releases** and import it into Morphe Manager.)*

## Patches

| Patch | What it does |
| --- | --- |
| **GmsCore support** | Targets **Morphe MicroG 8** (`app.morphe.android.gms`, [morphe.software/microg](https://morphe.software/microg)). Spoofs package/signature metadata and Firebase Installations headers, ties cached push-token version to MicroG 8 `firstInstallTime` (Morphe PR #7036), optionally spoofs GNP/Chime headers (PR #5145), adds `CallStyle` foreground-service crash guards (`NotificationManager.notify`, `Service.startForeground`/`stopForeground`, `ServiceCompat`), intercepts `GServicesProvider` `android_id` queries (passes through native non-zero IDs; supplies a persistent device-unique fallback only if null/`0`), and prompts once per 24h if MicroG 8 is missing. Default package: `app.morphe.googlevoice.relay`. |
| **Patch settings** | Purely manual / on-demand tools (accessible via **Voice → Settings → Patch settings** or long-pressing the Voice icon): **Fix Banner / Exemptions (Shizuku)** (fixes *"Check your settings, you may not be receiving phone calls"* and applies Doze/AppOps/standby/HyperOS exemptions to Patched Voice + MicroG 8 without touching Stock Voice), **Grant All Permissions (Shizuku)**, **Copy MacroDroid Shell Commands**, **Test MicroG Wake (Shizuku)**, **View & Copy Diagnostics**, live **Call recording** / **Debug log** toggles, and test emergency number editor. Exposes the headless `<PKG>.shizuku` `ping` provider call for cold-start pre-warming. |
| **Call recording** | Automatically records incoming and outgoing Wi-Fi / mobile data VoIP calls (both sides) to `Recordings/Google Voice/` (`Music/Google Voice/` on Android 10–11) as `.m4a`. Live-toggleable in **Patch settings**. |
| **Debug log** *(off until enabled)* | Live-toggleable capture to `Downloads/morphe-voice-relay-logcat-<time>.txt` (distinct filename prefix). Includes `MorpheRelay`, `MorpheMicroGSupport`, `MorpheCallStyleGuard`, `MorpheCallRecorder`, `GmsServicesProvider`, `TriggerReceiver`, `GmsGcm`/`McsService`, HyperOS Greeze/Autostart, and Voice logs with clean device/permissions/package/`GSF android_id` header snapshot when Shizuku is active. |
| **Default phone app** | Enables `ROLE_DIALER` eligibility and basic carrier in-call UI with an always-on 4-tier 911 emergency call override (`TelecomManager.placeCall` → Shizuku `CALL_PRIVILEGED`/`CALL_EMERGENCY` → guarded 5× power SOS for real emergency numbers only → preloaded stock Phone/Emergency dialer). Optional `testEmergencyNumber` setting (never triggers Tier 3). |
| **Developer: Emergency tier controls** *(off by default)* | Unlocks master and per-tier (Tiers 1–3) switches in **Patch settings** for safe testing. Leave off for daily use. |

## MacroDroid + Shizuku Setup

1. Install **Morphe MicroG 8.0.2+** (`app.morphe.android.gms`) from [MorpheApp/morphe-microg releases](https://github.com/MorpheApp/morphe-microg/releases/latest) and sign in to your Google account.
2. Keep **Stock Google Voice** (`com.google.android.apps.googlevoice`) **enabled** (`enabled=0`) and signed into the same account so MacroDroid can detect its incoming-call notifications (configure MacroDroid to silence/dismiss Stock Voice's incoming-call notifications).
3. Install the patched app (`app.morphe.googlevoice.relay`), sign in via MicroG 8, and open **Patch settings**.
4. With **Shizuku** running and authorized:
   - Tap **Fix Banner / Exemptions (Shizuku)** (includes Xiaomi HyperOS `10008`/`10021`, `MILLET_NO_RESTRICT_APP`, `com.miui.game.allowlist`, and `aurogon_enable` exemptions on Xiaomi devices).
   - Tap **Grant All Permissions (Shizuku)** (resolves Android partial `PHONE`-group grants and sets AppOps `allow`).
   - Tap **Copy MacroDroid Shell Commands** and paste the copied script into your MacroDroid incoming-call trigger (run with Shizuku).
   - Tap **Test MicroG Wake (Shizuku)** to verify `unstop`, `tempwhitelist`, conditional headless `ping`, and `app.morphe.gms.gcm.RECONNECT` (or `org.microg.gms.gcm.FORCE_TRY_RECONNECT` fallback if `app.morphe.android.gms:persistent` is dead).

> **Note:** Never add `am start` (launching a UI Activity) to the MacroDroid action. Incoming calls only ring and record when Patched Voice receives its native `parcel_type=2` FCM push via MicroG 8.

## Side-by-Side Coexistence Caveat (MicroG 8 1-to-1 Alias)

Verified in `MorpheApp/morphe-microg` (`GcmDatabase.java`): `TABLE_PACKAGE_ALIASES` maps `spoofed_package → real_package` with `CONFLICT_REPLACE` and `LIMIT 1`.

Because both `app.morphe.googlevoice` and `app.morphe.googlevoice.relay` spoof `com.google.android.apps.googlevoice`, **both can stay installed side-by-side without losing data, but only ONE can actively receive MicroG 8 pushes at a time** — whichever build most recently registered or refreshed its FCM token wins.

When switching to or testing `Voice-Patches-Relay`, disable (`pm disable-user`) or stop the other patched build, then open and re-register `app.morphe.googlevoice.relay` so MicroG 8 aliases `com.google.android.apps.googlevoice` to it.

## Compatibility

- **Required GmsCore:** Morphe MicroG `8.0.2+` (`app.morphe.android.gms`)
- **Target app:** Google Voice `2026.11.29.1036548152`, `2026.11.01.1014278023`, and experimental universal target
- **Tested devices:** Xiaomi 17 (HyperOS 4 / Android 17) & Samsung Galaxy Tab S8 (One UI / Android 16)

## Credits & License

- **Original project:** Based on [gvoice-patches](https://github.com/abegumbo-ui/gvoice-patches) by **abegumbo-ui**.
- **Relay edition:** Maintained by **deltaxsingh**.
- Licensed under **GPLv3** — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
