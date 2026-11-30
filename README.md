# Hermes Android

[简体中文](README.zh-CN.md) · English

A native Android chat app (Kotlin + Jetpack Compose) for the **Hermes Agent** on your Windows PC, reached over
Tailscale or the same Wi-Fi. A small **phone relay** on the PC speaks the same protocol as the Hermes desktop app, so
desktop sessions, Hermes slash commands, approvals and questions all work from the phone. Hermes itself is unmodified.

```
phone ──Tailscale or LAN──> PC relay :8643 ──loopback──> Hermes gateway
                            checks the key, mints          /api/ws, /api/*
                            gateway tickets
```

## Requirements

- **PC:** Windows 10 or 11 with PowerShell (built in).
- **Phone:** Android 10 or newer (minSdk 29).
- **Network:** [Tailscale](https://tailscale.com) on both devices, or both on the same Wi-Fi.
  A USB tether or phone hotspot may also work (see Step 5, verify).
- Optional: USB cable and `adb`, so the installer can install the app and pair the phone automatically.

---

## Step 1: Install Hermes Agent on Windows

Open **PowerShell** and run the official installer (command from the Hermes docs; verify it against the current page):

```powershell
iex (irm https://hermes-agent.nousresearch.com/install.ps1)
```

Then check it:

```powershell
hermes doctor           # health check (environment, provider, gateway)
hermes setup            # first-run wizard: pick a model/provider and enter its API key
hermes chat -q "hello"  # first chat from the terminal: you should get an answer
hermes --version        # verify: not confirmed in the docs; if it errors, skip it
```

> Hermes installs under `%LOCALAPPDATA%\hermes`. The phone installer looks for the venv there
> (`hermes-agent\venv`, or `installs\<id>\environments\<id>\venv`, which it links for you).
> Fix anything `hermes doctor` reports before continuing.

## Step 2: Gateway and the API key

```powershell
hermes gateway ensure   # starts or repairs the gateway (the installer calls this too)
```

The relay authenticates the phone with **`API_SERVER_KEY`** from the Hermes `.env`:

- File: `%LOCALAPPDATA%\hermes\.env` (default profile). Open with `notepad "$env:LOCALAPPDATA\hermes\.env"`.
- If the key is missing, the installer **generates it** and writes the same key into every profile's `.env`.
  Each edited file is backed up as `.env.bak-android`.
- It is a password. **Do not paste it into screenshots, issues or chats.** The installer never prints it;
  it copies it to the clipboard.

The phone does **not** need Hermes' OpenAI-compatible API server (port 8642). The relay talks to the gateway
directly, so leave `API_SERVER_ENABLED` as it is unless you need that API for something else.

## Step 3: Install the PC bundle (relay, tray, skills)

1. Download **`HermesAndroid-PC-<version>.zip`** from the latest release:
   <https://github.com/o12r/HermesAndroid/releases/latest>
2. Unzip it. It contains a `HermesAndroid-PC` folder.
3. Run the installer. Double-click **`install.cmd`** in that folder, or in PowerShell:

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File ".\HermesAndroid-PC\install.ps1"
   ```

   `install.cmd` already runs with `-ExecutionPolicy Bypass`, so the machine policy does not need to change.

**What the installer does** (safe to re-run):

| # | Action |
|---|---|
| 1 | Finds the Hermes venv Python (`hermes-agent\venv`, or the newer `installs\…` layout). |
| 2 | Reuses or generates `API_SERVER_KEY` and writes it to every profile's `.env`. |
| 3 | Copies the relay to `%LOCALAPPDATA%\hermes\launchers\`, registers the `Hermes_PhoneRelay` scheduled task (logon, wake, every 5 min), starts it and checks `/health`. |
| 4 | Finds a local APK (`-Apk`, or the debug build) for adb install. The phone gets updates from GitHub, not from this PC. |
| 5 | Installs the skills `hermes-android` and `hermes-agent-screen` into the profiles you choose (picker window, or console prompt). |
| 6 | Installs the **Hermes relay** tray icon (green / yellow / red for relay, gateway and Tailscale). It runs as administrator through its own scheduled task. |
| 7 | Installs the **virtual display driver** (SudoVDA) with one UAC prompt, unless already installed. See the note below. |
| 8 | Pairs the phone: over USB if one is connected, otherwise opens a page with two QR codes. |

Flags (pass them to `install.cmd`, or to `install.ps1` directly):

| Flag | Effect |
|---|---|
| `-PairOnly` | Only pair (another phone, or a new QR code). |
| `-NoAdb` | Don't use adb even if a phone is connected; always show the QR page. |
| `-User N` | Android user to pair (default 0). The installer warns if the app is also installed for other users. |
| `-Profiles a,b` / `-AllProfiles` | Choose skill profiles without asking. |
| `-Uninstall` | Remove everything it installed (see Uninstall). |

> **Firewall.** The installer adds an inbound rule *Hermes phone relay*: TCP 8643, Private and Domain profiles only.
> Creating a rule needs an elevated shell. Without it, the installer prints a warning and skips the rule, and the
> phone cannot reach the relay until you allow TCP 8643 yourself or re-run from an elevated PowerShell.
>
> **Virtual display driver.** Step 7 installs a third-party driver (SudoVDA, MIT licence) after a UAC prompt. The
> installer does **not** ask first and has **no flag to skip it**, which is a known gap. To refuse, cancel the UAC prompt.

**Verify the relay:**

```powershell
curl.exe http://127.0.0.1:8643/health     # expect JSON with "status": "ok"
```

If there is no answer, read `%LOCALAPPDATA%\hermes\launchers\phone-relay.log`, then re-run the installer.
Keys and tickets are never written to the log.

## Step 4: Install the phone app

- **Sideload:** download `HermesAndroid-<version>-<code>.apk` from the release (or use the first QR code on the pairing
  page). Allow "Install unknown apps" for your browser or file manager, then install.
- **adb over USB:** `adb install -r HermesAndroid-<version>-<code>.apk`. The installer does this itself when a phone is
  connected over USB with debugging authorised.

## Step 5: Pair the phone

Pairing uses the link `hermes://pair?url=…&lan=…&key=…`. Scanning the QR code, or the installer over USB, fills in the
address and key. By hand: **Settings → Server URL**, enter the address, and paste the key (verify the exact menu label).

**Address formats** (port **8643**; the relay listens on all interfaces):

| Network | Address |
|---|---|
| Tailscale | `http://<tailscale-ip>:8643`, the `100.x.y.z` address (`tailscale ip -4` on the PC) |
| Tailscale, by name | `http://<machine>.<tailnet>.ts.net:8643` (needs MagicDNS; verify) |
| Same Wi-Fi / LAN | `http://<lan-ip>:8643` (verify: the app's network security config is documented for Tailscale hosts only; LAN http may be refused) |

- **Cleartext http** is accepted for Tailscale (`100.64.0.0/10`) and `*.ts.net` hosts. Other addresses may be refused by
  the app; verify before relying on LAN http.
- **Several addresses:** the app supports multiple server entries (verify how it chooses between them).
- **USB tethering or phone hotspot:** the PC gets an address on that link; the installer's LAN detection may not pick it (verify).
- **Pairing page again:** tray → *Show pairing QR code*, or `install.cmd -PairOnly`.

## Step 6: First chat

1. Open the app. The server should show as connected.
2. Choose a profile (the chip at the top) and tap **New chat**.
3. Send `hello`. The reply streams in, with a status line for tool use and thinking.
4. Sessions started on the PC (desktop or TUI) appear in the list.

If the app says the PC is unreachable, see Troubleshooting.

---

## Features

- **Sessions per profile:** every session, including ones started on the desktop or in the TUI. Open or resume, rename,
  delete, new chat. Chats started on the phone are stored as desktop (`local`) sessions.
- **Streaming replies** with markdown and a tool / thinking status line. **Stop** interrupts the turn.
- **Model and Thinking chips:** the list comes from the authenticated providers. The choice is saved per profile and sent with each prompt.
- **Slash commands** with autocomplete. Phone-side: `/new`, `/model`, `/think`, `/retry`, `/stop`, `/profile`, `/sessions`,
  `/delete confirm`, `/help`. Everything else runs on Hermes, including `/usage`, `/title`, `/compress` and `/<skill>`.
- **Approvals and questions:** dialogs with the choices Hermes offers (once / session / always / deny), or a question with choices or free text.
- **Attachments:** images are downscaled to 1600 px JPEG; text files up to 200 KB are inlined. Attaching files from
  storage needs the **All files access** permission (Android Settings → Apps → Hermes → Permissions; verify the menu name).
- **Push notifications (ntfy):** when the app is closed, the relay sends a short, generic message (reply, approval, cron, subagent)
  to an [ntfy](https://ntfy.sh) topic. The phone's subscriber shows it.
  - **Set the topic:** Settings → Push (ntfy) (verify the menu label). Use letters, digits, `-` and `_` (up to 64 characters).
    **Use a random topic:** anyone who knows it can read the notifications.
  - Default server `https://ntfy.sh`; a self-hosted ntfy URL can be set in the same place.
  - Message bodies contain no chat or command text.
  - The relay sends only while no phone is connected (verify the 30-second grace period).
- **Skills and plugins (Admin):** list, search, install, enable, disable and remove Hermes skills and plugins from the phone.
- **PC files and PC stats:** browse and transfer files on the PC, and see PC resource stats. Whole-PC power is shown as an estimate (readable CPU/DRAM/GPU counters only) with a 5-minute chart.
- **Virtual display (optional):** the agent's own virtual screen, controlled from the phone (Settings → PC agent screen) or the tray.
  Needs the driver from Step 3. The `hermes-agent-screen` skill is installed alongside.
- **Themes and language:** System / Light / Dark / True black; System / English / 中文; accents from Material You.
- **Reconnects** on network regain and app resume. A red banner with Retry shows when the PC is unreachable.

## Updating

- **Phone app:** checked at launch and resume (at most every 6 hours), or via **Settings → Check for updates**.
  The app checks GitHub Releases (`o12r/HermesAndroid`) only. The first update asks once for "Install unknown apps".
- **PC bundle:** tray → **Check for updates** downloads the latest `HermesAndroid-PC-*.zip` and overwrites the launcher files and skills.
  It does **not** restart anything or change the firewall rule or the driver. Then tray → *Restart relay* (and restart the tray),
  or run `install.cmd` from the new bundle for a full update.
- **Hotfixes:** `hotfix.json` (banner, minimum version code, relay URL override, feature flags) is read on launch. No reinstall needed.

Restart from the phone: the PC page has Restart buttons for the gateway, the relay and the tray. Each asks first. The relay and tray restarts drop the connection for a few seconds.

## Troubleshooting

| Symptom | Check / fix |
|---|---|
| Phone cannot connect | Tailscale is connected on both devices (`tailscale status`). On the PC, `curl.exe http://127.0.0.1:8643/health` answers. The address is right (`http://`, `:8643`). Then check the firewall (next row). |
| Works on the PC, not from the phone | Add an inbound TCP 8643 rule for Private/Domain, or re-run `install.cmd` from an elevated PowerShell. A Public-profile network may need the rule too (verify). |
| **401 Unauthorized** | The phone's key differs from the PC's `API_SERVER_KEY`. Re-pair with `install.cmd -PairOnly`, or paste the key from `%LOCALAPPDATA%\hermes\.env` into Settings without showing it on screen. |
| Relay not restarted after an update | The old relay process is still running. Tray → *Restart relay*, or re-run `install.cmd`. Check `launchers\phone-relay.log`. |
| Relay answers but the gateway does not | Run `hermes gateway ensure`, then re-run `install.cmd`. |
| App breaks after `hermes update` | The phone protocol is internal to Hermes and can change. Read `phone-relay.log`, then re-run `install.cmd` (this re-links the venv). |
| adb wireless install hangs | The installer only uses a USB device that `adb devices` lists as `device`. Re-run with `-NoAdb` for the QR page, or sideload the APK. |
| Attachment path error | Grant **All files access** to Hermes on the phone (see Features). |
| Push not arriving | The topic must match in the app. The PC needs internet access to reach ntfy. Set Hermes to **unrestricted** battery use (verify the menu path); aggressive battery savers kill the subscriber. Nothing is pushed while the phone is connected. |
| Tray shows the gateway as red | `hermes gateway ensure`, or tray → *Restart gateway*. |

- Phone: PC page > Restart. If it shows "Restart failed", check the tray and `phone-relay.log` in `%LOCALAPPDATA%\hermes\launchers`.

## Uninstall

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File ".\HermesAndroid-PC\install.ps1" -Uninstall
# or double-click install.cmd with -Uninstall
```

This removes the relay and its scheduled tasks, the tray, both skills (from **all** profiles), the update folder and the
virtual display driver (one UAC prompt). `API_SERVER_KEY` lines in the `.env` files are **kept**; delete them yourself if
you no longer want them. Uninstall the phone app as usual.

## Building from source

Developer path. End users can skip this.

```powershell
cd HermesAndroid
.\gradlew.bat assembleDebug --console=plain
# APK: app\build\outputs\apk\debug\app-debug.apk   (debug-signed, about 65 MB)
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

- Needs **JDK 21** (`JAVA_HOME` or `org.gradle.java.home`) and the **Android SDK** (`sdk.dir` in `local.properties`).
- Version lives in `version.properties`. `scripts/release.py` bumps it, builds and publishes:
  `python scripts/release.py --notes "What changed"`; add `--github` for a GitHub release; `--hotfix` publishes `hotfix.json` only.
  Release assets: `HermesAndroid-<version>-<code>.apk` and `HermesAndroid-PC-<version>.zip`.
- Updates must be signed with the same key as the installed app. Debug builds use your local debug keystore.

## Licence

No licence file exists in this repository yet (verify and add one before publishing). The bundled SudoVDA driver is MIT-licensed.

[简体中文版本](README.zh-CN.md)
