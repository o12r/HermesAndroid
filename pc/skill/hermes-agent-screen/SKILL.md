---
name: hermes-agent-screen
description: Use when GUI work should not take the user's screen. Agent virtual screen, screen off.
---

# Agent virtual screen (work without taking the user's screen)

> **Do not edit this skill.** It is shipped with HermesAndroid and is overwritten on every update (install.ps1 / tray "Check for updates"). Keep machine-specific facts (IP addresses, device serials, paths, profile names) in the profile's memory or AGENTS.md instead.


An open-source virtual monitor driver (SudoVDA, MIT; never Parsec) gives the agent its own screen. CLI (JSON output):
`python -I "%LOCALAPPDATA%\hermes\launchers\hermes-vdisplay.py" <cmd>`

**Design:** one resident daemon (`_daemon`, started on demand, exits when nothing is wanted) owns every virtual monitor.
It runs elevated through the scheduled task `HermesVDisplayGuard` (so it can also move admin windows), and the CLI is a
thin client over a localhost socket. It writes `%LOCALAPPDATA%\hermes\vdisplay\state.json` after every change, and
`status` comes from that file. Driver install/uninstall: done by `install.cmd` / `install.cmd -Uninstall`, or run `install-vdd.ps1 [-Uninstall]`
(one UAC prompt; it also registers/removes the task). Phone elevation cannot run it: driver changes need a UAC click.

**Two independent switches:** `agent screen` (on/off) and `screen off` (on/off). Toggling one never changes the other.

| Command | Effect |
|---|---|
| `status` | installed / `agent` / `screen_off` / `agents` / geometry / daemon (`elevated`) |
| `mode <W>x<H>@<Hz>` | change this session's agent screen resolution + refresh rate (e.g. `mode 1920x1080@60`; 320..7680 x 240..4320, 1..500 Hz). JSON has `agent_mode` + `geometry`; `{ok:false,error}` if the driver refuses. Windows on the screen are moved back; remembered per session. `status` shows `agent_mode` |
| `on --mode <W>x<H>@<Hz>` | agent screen on with that mode |
| `on` / `off` | this session's agent screen on (right of the other screens) / off. Screen-off state is not touched |
| `screen off` / `screen on` | physical screens dark + user windows moved to stand-in user screens / restored. Works with the agent screen on or off; real input also turns it back on |
| `screen dim` / `screen undim` | **UNSTABLE (experimental)**, prefer `screen off`. Light alternative: only cuts the monitors' power (nothing detached, no window moves, no daemon). **Any** input wakes it, including `click`/`type`; use `bg-*` while dim. Needs Modern Standby off (`powercfg /a` must not list "S0 Low Power Idle"), else the network can drop. Not sleep. |
| `launch -- <cmd...>` | start an app on the agent screen (registered as an agent window), without focus |
| `move <hwnd\|title> virtual\|main` | move a window; `virtual` registers it, `main` unregisters it and shows it to the user |
| `windows` | list top-level windows with their display |
| `shot [out.png]` | screenshot of the agent screen (prints the path) |
| `screens` | every screen (what the phone screen manager shows) |
| `bg-click` / `bg-type` / `bg-key` | background input to a window without focus or cursor (real input only as fallback `click` / `type`) |

Phone app: Settings -> PC agent screen (relay `POST /vdisplay/status|on|off|screen-off|screen-on`).

Rules for the agent:
- Do GUI work on the agent screen: `on`, then `launch` the app there. Never steal the user's focus or cursor; use
  `bg-click` / `bg-type` / UIA first.
- Only windows on the agent list may stay there. The daemon moves every other window (including ones the user drags
  over) back to the main screen without activating it, and keeps the user's mouse off the agent screen.
- **When the user needs to see something, bring it to them:** `move <window> main`.
- Turn it `off` when the task is done, unless the user asked to keep it.
- `screen off` blanks the user's screens: only use it when the user asked for it. Their windows go to the user screen
  (never the agent screen); `screen on` or any real input puts them back.
- Screens of sessions missing from the gateway's live list are reclaimed after 60 minutes; a made-up session id is
  never live. Details: `launchers\hermes-vdisplay.py` docstring, repo `pc/vdisplay/README.md`.

Pitfalls (seen when a sub-agent drove the screen):
- **Sub-agents are not in the live list**, so their agent screen is reclaimed after 60 minutes (`status` then shows
  `agent:false`, `shot` fails with "agent screen is off"). Run a whole GUI step in ONE shell call (`on` -> `move` ->
  `shot`/click), and re-run `on` at the start of every call; never assume it is still on from a previous call.
- Use one stable id for all calls of a task: `HERMES_VDISPLAY_SESSION=<name>` (the same value every call); without it the
  id comes from `HERMES_SESSION_ID` and differs per process.
- **Elevated apps** (e.g. `vmconnect.exe`, Hyper-V Manager) cannot be launched or closed from a normal process: launch with
  `powershell Start-Process <exe> -Verb RunAs` through `launch`, and close them from an elevated script (WM_CLOSE from a
  normal process is ignored).
- Windows can drift back to the main screen (the user's stand-in): check `windows`, `move <hwnd> virtual` again before
  each `shot`; a flat grey/black capture means the window is not where you think.
- `bg-key` needs the target window resolved to the right hwnd; verify with `windows` first.
- `screen off` state is the daemon's: after a long-running daemon misbehaves (stand-in missing), `screen on` then
  `screen off` rebuilds it.
