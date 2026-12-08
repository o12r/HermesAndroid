"""Phone relay: exposes the Hermes desktop WebSocket protocol (hermes-gateway-v1) on Tailscale.

The gateway's /api/ws listens on loopback only and needs a single-use ticket that only a local
process can mint (`hermes gateway attach`). This relay:
  * listens on RELAY_HOST:RELAY_PORT (all addresses, :8643; a paired device's token required),
  * authenticates the phone only with a per-device token (hdt_...) from pairing
    (POST /pair/claim with a one-time code; see pair_protocol.md),
  * mints a fresh ticket for the requested profile and pipes frames both ways, unmodified.
Run with the Hermes venv python. Never logs keys or tickets.
"""
import asyncio, base64, ctypes, hashlib, hmac, io, json, logging, os, re, secrets, shutil, socket, subprocess, sys, tempfile, threading, time
from ctypes import wintypes
from pathlib import Path
from urllib.parse import quote, urlencode
from aiohttp import web, ClientSession, ClientTimeout, WSMsgType

HERMES_HOME = Path(os.environ.get("LOCALAPPDATA", "")) / "hermes"
HOST = os.environ.get("RELAY_HOST", "0.0.0.0")  # all addresses: Tailscale + LAN (device token required)
PORT = int(os.environ.get("RELAY_PORT", "8643"))
HERMES = str(HERMES_HOME / "bin" / "hermes.exe")
LOG = Path(os.environ.get("RELAY_LOG") or HERMES_HOME / "launchers" / "phone-relay.log")
logging.basicConfig(filename=LOG, level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("relay")


NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)  # no console window for hermes.exe children


def profile_ok(p: str) -> bool:
    return p == "default" or (re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", p or "") is not None
                              and (HERMES_HOME / "profiles" / p).is_dir())


IO_THREADS = 32      # worker threads for blocking work (file/yaml/stat); keeps the event loop free for sockets
_IO_POOL = None


def _io(fn, *a):
    """Run blocking [fn] on the dedicated thread pool so one slow disk/yaml/subprocess call never stalls other phones."""
    return asyncio.get_running_loop().run_in_executor(_IO_POOL, fn, *a)


_HTTP = None         # one shared aiohttp client (keep-alive pool) for all proxied /api calls


def _http():
    global _HTTP
    if _HTTP is None or _HTTP.closed:
        from aiohttp import TCPConnector
        _HTTP = ClientSession(connector=TCPConnector(limit=100, limit_per_host=50, keepalive_timeout=30))
    return _HTTP


_ATTACH_SEM = None   # created lazily inside the running loop: at most 3 `gateway attach` subprocesses at once
MAX_WS = 64          # simultaneous phone sockets; more get 503 instead of exhausting the PC
_WS_COUNT = 0
SEND_TIMEOUT = 30    # a phone that stops reading is dropped instead of stalling the pump (and memory) forever


USE_INTERACTIVE_TICKET = True
_NO_PROFILE_METHODS = {"client.capabilities"}  # strict schema without `profile` (tui_gateway/contracts/liveness.py)


def inject_profile(text: str, profile: str) -> str:
    """Host-scoped socket: /api/ws ignores ?profile=, so stamp the socket's profile into every request, as the
    Desktop app's requestGatewayForProfile does. The gateway forwards it to that profile's authority and strips it
    for the launch profile (gateway/session_controls.py _PROFILE_IMPLICIT). Replies to server requests (no
    `method`) and requests that already name a profile pass untouched."""
    try:
        d = json.loads(text)
    except ValueError:
        return text
    if not isinstance(d, dict) or not isinstance(d.get("method"), str) or d["method"] in _NO_PROFILE_METHODS:
        return text
    params = d.get("params")
    if params is None:
        params = d["params"] = {}
    if not isinstance(params, dict) or "profile" in params:
        return text
    params["profile"] = profile
    return json.dumps(d, ensure_ascii=False)


async def attach(profile: str) -> dict:
    """Upstream WebSocket for *profile*. Fast path: a host-scoped ``interactive`` ticket from the long-lived ticket
    server (~30 ms, the Desktop app's own route: one socket per ``?profile=``). Fallback: ``hermes gateway attach``
    (~13 s each; a reconnect storm of a dozen sockets queued behind it kept every client spinning)."""
    # The native /api/ws ignores ?profile=: the socket is host-scoped and the caller MUST pass every request through
    # inject_profile(..., a["inject"]) or it is answered for the gateway's launch profile.
    if USE_INTERACTIVE_TICKET:
        try:
            origin, t = await TICKETS.ticket(profile, "interactive")
            url = origin.replace("http", "ws", 1).rstrip("/") + "/api/ws"
            return {"url": url, "protocols": ["hermes-gateway-v1", "hermes-gateway-ticket." + t], "inject": profile}
        except Exception as e:
            log.info("interactive ticket for %s failed (%s); falling back to gateway attach", profile, e)
    return await _attach_slow(profile)


async def _attach_slow(profile: str) -> dict:
    global _ATTACH_SEM
    if _ATTACH_SEM is None:
        _ATTACH_SEM = asyncio.Semaphore(8)  # each attach is a ~13 s subprocess; 3 queued a reconnect storm for minutes
    async with _ATTACH_SEM:
        try:
            return await _attach(profile)
        except Exception as e:
            log.info("attach %s failed (%s); retrying once", profile, e)
            await asyncio.sleep(1.5)
            return await _attach(profile)


async def _attach(profile: str) -> dict:
    args = [HERMES] + ([] if profile == "default" else ["-p", profile]) + ["gateway", "attach", "--start", "--json"]  # --start: works without the desktop app open
    proc = await asyncio.create_subprocess_exec(*args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, creationflags=NO_WINDOW)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), timeout=60)
    except asyncio.TimeoutError:
        proc.kill(); raise RuntimeError("gateway attach timed out")
    lines = out.decode("utf-8", "replace").strip().splitlines()
    d = json.loads(lines[-1]) if lines else {}
    if d.get("state") != "ready" or not d.get("url"):
        raise RuntimeError(f"gateway not ready ({d.get('state')}, {d.get('reason_code')})")
    return d


class TicketServer:
    """One long-lived `hermes gateway tickets --serve`: a fresh single-use native-http ticket per request."""
    def __init__(self):
        self.proc = None; self.origin = None; self.lock = asyncio.Lock(); self.n = 0

    async def _start(self):
        self.proc = await asyncio.create_subprocess_exec(
            HERMES, "-p", "default", "gateway", "tickets", "--serve", stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, creationflags=NO_WINDOW)
        hello = json.loads(await asyncio.wait_for(self.proc.stdout.readline(), 60))
        self.origin = (hello.get("endpoint") or {}).get("api_origin")
        if not self.origin:
            raise RuntimeError("ticket server: no api_origin")

    async def ticket(self, profile: str, purpose: str = "native-http"):
        async with self.lock:
            for attempt in (1, 2):
                try:
                    if self.proc is None or self.proc.returncode is not None:
                        await self._start()
                    self.n += 1
                    req = {"id": str(self.n), "purpose": purpose}
                    if profile != "default" and purpose != "interactive":  # interactive is host-scoped; ?profile= on the socket picks
                        req["profile"] = profile
                    self.proc.stdin.write((json.dumps(req) + "\n").encode()); await self.proc.stdin.drain()
                    r = json.loads(await asyncio.wait_for(self.proc.stdout.readline(), 30))
                    if not r.get("ok") or not r.get("ticket"):
                        raise RuntimeError(f"ticket refused: {r.get('error') or r.get('reason')}")
                    return self.origin, r["ticket"]
                except Exception:
                    if self.proc is not None and self.proc.returncode is None:
                        self.proc.kill()
                    self.proc = None
                    if attempt == 2:
                        raise


TICKETS = TicketServer()
_FWD_HEADERS = ("content-type", "accept")


async def http_proxy(req: web.Request):
    """Forward /api/* to the gateway's native HTTP API (the desktop app's sessions/messages routes)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    profile = req.query.get("profile", "default")
    if not profile_ok(profile):
        return web.json_response({"error": "unknown profile"}, status=404)
    try:
        origin, ticket = await TICKETS.ticket(profile)
    except Exception as e:
        log.warning("ticket failed: %s", e)
        return web.json_response({"error": f"gateway unavailable: {e}"}, status=503)
    headers = {k: v for k, v in req.headers.items() if k.lower() in _FWD_HEADERS}
    headers["x-hermes-gateway-ticket"] = ticket
    body = await req.read()
    try:
        s = _http()
        async with s.request(req.method, origin + req.path_qs, headers=headers, data=body or None,
                             timeout=__import__("aiohttp").ClientTimeout(total=120)) as r:
            data = await r.read()
            return web.Response(status=r.status, body=data,
                                content_type=(r.content_type or "application/json"))
    except Exception as e:
        log.warning("proxy %s failed: %s", req.path, e)
        return web.json_response({"error": f"gateway unavailable: {e}"}, status=502)


UPDATES = HERMES_HOME / "launchers" / "app-updates"


async def app_files(req: web.Request):
    """In-app updates/hotfix for any android-dev app: launchers/app-updates/<app>/{latest.json,hotfix.json,app.apk}."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    app_id, what = req.match_info["app"], req.match_info["what"]
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", app_id):
        return web.json_response({"error": "bad app"}, status=404)
    d = UPDATES / app_id
    if what in ("latest.json", "hotfix.json"):
        f = d / what
        return web.FileResponse(f, headers={"Cache-Control": "no-store"}) if f.is_file() else web.json_response({"error": "none"}, status=404)
    if what == "apk":
        f = d / "app.apk"
        return web.FileResponse(f, headers={"Content-Type": "application/vnd.android.package-archive"}) if f.is_file() \
            else web.json_response({"error": "none"}, status=404)
    return web.json_response({"error": "not found"}, status=404)


async def fs_op(req: web.Request):
    """POST /fs/stat|mkdir {"path": "C:\\..."}: lets the phone check / create a project folder. Absolute paths only."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        body = await req.json()
        raw = str(body.get("path", "")).strip()
        keep = [str(k) for k in (body.get("keep") or []) if k]
    except Exception:
        return web.json_response({"error": "bad request"}, status=400)
    op = req.match_info["op"]
    if op == "list" and not raw:
        return web.json_response(await _io(_fs_roots))
    p = Path(os.path.expandvars(os.path.expanduser(raw)))
    if not raw or not p.is_absolute():
        return web.json_response({"error": "path must be absolute"}, status=400)
    if op == "list":
        try:
            return web.json_response(await _io(_fs_list, p))
        except OSError as e:
            return web.json_response({"error": f"{e.strerror or e}"}, status=400)
    if op in ("pin", "unpin"):
        if not await _io(p.is_dir):
            return web.json_response({"error": "not a folder"}, status=400)
        try:
            err = await _io(_fs_pin, p, op == "pin")
        except Exception as e:
            err = str(e)
        if err:
            return web.json_response({"error": err}, status=400)
        log.info("phone %sned %s in Quick access", op, p)
        return web.json_response({"ok": True})
    if op == "rename":
        new = str(body.get("new", "")).strip()
        if not new or any(c in new for c in '\\/:*?"<>|') or new in (".", ".."):
            return web.json_response({"error": "invalid name"}, status=400)
        try:
            await _io(lambda: p.rename(p.with_name(new)))
        except OSError as e:
            return web.json_response({"error": f"rename failed: {e.strerror or e}"}, status=400)
        log.info("phone renamed %s -> %s", p, new)
        return web.json_response({"ok": True})
    if op == "delete":
        try:
            err = await _io(_fs_delete, p, keep)
        except OSError as e:
            return web.json_response({"error": f"delete failed: {e.strerror or e}"}, status=400)
        if err:
            return web.json_response({"error": err}, status=400)
        log.info("phone deleted %s", p)
        return web.json_response({"ok": True})
    if op == "stat":
        ex, isdir = await _io(lambda: (p.exists(), p.is_dir()))
        return web.json_response({"exists": ex, "dir": isdir})
    if op == "mkdir":
        try:
            await _io(lambda: p.mkdir(parents=True, exist_ok=True))
        except OSError as e:
            return web.json_response({"error": f"mkdir failed: {e.strerror or e}"}, status=400)
        log.info("phone created folder %s", p)
        return web.json_response({"exists": True, "dir": True})
    if op == "rmdir":
        # Delete a project's own folder. Refuses roots, the user's home, Hermes' own data and any folder that
        # contains (or is) another project's folder (`keep`).
        def _key(x: Path) -> str:
            return os.path.normcase(os.path.abspath(str(x))).rstrip("\\/")
        def _rm():
            import shutil
            if not p.exists():
                return None
            if not p.is_dir() or p.is_symlink():
                return "not a plain folder"
            k = _key(p)
            if p.parent == p or len(Path(k).parts) < 3:
                return "refusing to delete a drive root or top-level folder"
            for guard in (Path.home(), HERMES_HOME, Path(os.environ.get("SystemRoot", "C:\\Windows")),
                          Path(os.environ.get("ProgramFiles", "C:\\Program Files"))):
                g = _key(guard)
                if k == g or g.startswith(k + os.sep):
                    return "refusing to delete a protected folder"
            for o in keep:
                ok = _key(Path(o))
                if ok == k or ok.startswith(k + os.sep):
                    return "folder contains another project's folder"
            shutil.rmtree(p)
            return None
        try:
            err = await _io(_rm)
        except OSError as e:
            return web.json_response({"error": f"delete failed: {e.strerror or e}"}, status=400)
        if err:
            return web.json_response({"error": err}, status=400)
        log.info("phone deleted folder %s", p)
        return web.json_response({"exists": False, "dir": False})
    return web.json_response({"error": "not found"}, status=404)


_QA = {"t": 0.0, "v": []}


def _fs_quick() -> list:
    """Windows Quick access folders (pinned + frequent), read through the shell; cached for a minute."""
    if _QA["v"] and time.time() - _QA["t"] < 60:
        return _QA["v"]
    ps = ("[Console]::OutputEncoding=[Text.Encoding]::UTF8; $o=(New-Object -ComObject Shell.Application)"
          ".Namespace('shell:::{679F85CB-0220-4080-B29B-5540CC05AAB6}'); if($o){$o.Items()|%{ $_.Name+'|'+$_.Path }}")
    out, seen = [], set()
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", ps], capture_output=True, timeout=10,
                           creationflags=0x08000000)
        for line in r.stdout.decode("utf-8", "replace").splitlines():
            name, _, p = line.strip().partition("|")
            if p and p.upper() not in seen and os.path.isdir(p):
                seen.add(p.upper()); out.append({"name": name or os.path.basename(p), "dir": True, "size": 0, "mtime": 0, "path": p})
    except Exception:
        pass
    _QA["t"], _QA["v"] = time.time(), out[:24]
    return _QA["v"]


def _fs_pin(p: Path, pin: bool) -> str | None:
    """Pin / unpin a folder in Windows Quick access through the shell verbs; returns an error text or None.
    Unpin must be invoked on the item as listed *inside* Quick access (pinned -> unpinfromhome, frequent -> removefromhome)."""
    if pin:
        ps = ("$f=(New-Object -ComObject Shell.Application).Namespace($env:HFS_P); if(-not $f){exit 2}; $f.Self.InvokeVerb('pintohome')")
    else:
        ps = ("$n=(New-Object -ComObject Shell.Application).Namespace('shell:::{679F85CB-0220-4080-B29B-5540CC05AAB6}'); "
              "$t=$env:HFS_P.TrimEnd('\\').ToLower(); $hit=$null; "
              "foreach($i in $n.Items()){ if($i.Path -and $i.Path.TrimEnd('\\').ToLower() -eq $t){ $hit=$i; break } }; "
              "if(-not $hit){exit 3}; $names=@($hit.Verbs()|%{ $_.Name.Replace('&','') }); "
              "foreach($v in $hit.Verbs()){ $nm=$v.Name.Replace('&',''); if($nm -match 'Unpin from Quick access|取消固定|从“快速访问”取消固定|Remove from Quick access|从“快速访问”删除'){ $v.DoIt(); exit 0 } }; "
              "try{ $hit.InvokeVerb('unpinfromhome'); exit 0 }catch{}; try{ $hit.InvokeVerb('removefromhome'); exit 0 }catch{}; exit 4")
    env = dict(os.environ, HFS_P=str(p))
    r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", ps], capture_output=True, timeout=20,
                       env=env, creationflags=0x08000000)
    _QA["t"] = 0.0
    if r.returncode == 3:
        return "not in Quick access"
    return None if r.returncode == 0 else "could not pin/unpin this folder"


def _fs_roots() -> dict:
    home = str(Path.home())
    drives = []
    try:
        import string
        drives = [f"{c}:\\" for c in string.ascii_uppercase if os.path.exists(f"{c}:\\")]
    except Exception:
        pass
    return {"path": "", "parent": None, "home": home, "quick": _fs_quick(),
            "items": [{"name": d, "dir": True, "size": 0, "mtime": 0, "path": d} for d in drives]}


def _fs_list(p: Path) -> dict:
    if not p.is_dir():
        raise NotADirectoryError(20, "not a folder")
    items = []
    with os.scandir(p) as it:
        for e in it:
            try:
                st = e.stat()
                items.append({"name": e.name, "dir": e.is_dir(), "size": 0 if e.is_dir() else st.st_size,
                              "mtime": int(st.st_mtime)})
            except OSError:
                items.append({"name": e.name, "dir": False, "size": 0, "mtime": 0})
            if len(items) >= 5000:
                break
    items.sort(key=lambda x: (not x["dir"], x["name"].lower()))
    parent = "" if p.parent == p else str(p.parent)
    return {"path": str(p), "parent": parent, "home": str(Path.home()), "items": items}


def _fs_delete(p: Path, keep: list):
    """Delete a file or folder. Refuses drive roots, the user's home, Hermes' own data, system folders and anything
    that contains one of `keep` (other projects' folders)."""
    import shutil
    def _key(x: Path) -> str:
        return os.path.normcase(os.path.abspath(str(x))).rstrip("\\/")
    if not p.exists() and not p.is_symlink():
        return "not found"
    k = _key(p)
    if p.parent == p or len(Path(k).parts) < 3:
        return "refusing to delete a drive root or top-level folder"
    for guard in (Path.home(), HERMES_HOME, Path(os.environ.get("SystemRoot", "C:\\Windows")),
                  Path(os.environ.get("ProgramFiles", "C:\\Program Files"))):
        g = _key(guard)
        if k == g or g.startswith(k + os.sep):
            return "refusing to delete a protected folder"
    for o in keep:
        ok = _key(Path(o))
        if ok == k or ok.startswith(k + os.sep):
            return "folder contains another project's folder"
    if p.is_dir() and not p.is_symlink():
        shutil.rmtree(p)
    else:
        p.unlink()
    return None


def _fs_auth(req: web.Request) -> bool:
    return _authed(req)


async def fs_download(req: web.Request):
    """GET /fs/download?path=C:\\file: streams a PC file to the phone (ranges supported)."""
    if not _fs_auth(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    p = Path(os.path.expandvars(os.path.expanduser(req.query.get("path", ""))))
    if not p.is_absolute() or not await _io(p.is_file):
        return web.json_response({"error": "not a file"}, status=404)
    return web.FileResponse(p, headers={"Content-Disposition": "attachment; filename*=UTF-8''" + quote(p.name)})


async def fs_upload(req: web.Request):
    """POST /fs/upload?path=<folder>&name=<file name>[&overwrite=1]: raw body is written into that PC folder."""
    if not _fs_auth(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    d = Path(os.path.expandvars(os.path.expanduser(req.query.get("path", ""))))
    name = req.query.get("name", "").strip()
    if not d.is_absolute() or not await _io(d.is_dir):
        return web.json_response({"error": "not a folder"}, status=400)
    if not name or any(c in name for c in '\\/:*?"<>|') or name in (".", ".."):
        return web.json_response({"error": "invalid name"}, status=400)
    dest = d / name
    if dest.exists() and req.query.get("overwrite") != "1":
        return web.json_response({"error": "exists"}, status=409)
    tmp = d / (name + ".hermes-part")
    try:
        with open(tmp, "wb") as f:
            async for chunk in req.content.iter_chunked(1 << 20):
                await _io(f.write, chunk)
        await _io(lambda: os.replace(tmp, dest))
    except OSError as e:
        await _io(lambda: tmp.unlink(missing_ok=True))
        return web.json_response({"error": f"upload failed: {e.strerror or e}"}, status=400)
    log.info("phone uploaded %s", dest)
    return web.json_response({"ok": True})


VDISPLAY = HERMES_HOME / "launchers" / "hermes-vdisplay.py"   # open-source virtual display CLI (pc/vdisplay)
# on/off = agent screen; screen-off/screen-on = main screen dark + user windows on the user screen (independent)
# no "on": only the agent opens its own screen; the phone can only see and close it
VD_OPS = {"status": ["status"], "off": ["off"], "screens": ["screens"], "screen-off": ["screen", "off"],
          "screen-on": ["screen", "on"], "dim": ["screen", "dim"], "undim": ["screen", "undim"], "extend": ["mode", "extend"], "second-only": ["mode", "second-only"],
          "mode": ["mode"]}   # mode: POST {"w","h","hz"[,"session"]} sets the agent screen mode; without w/h/hz it reads it


async def vdisplay_op(req: web.Request):
    """POST /vdisplay/status|on|off|screen-off|screen-on: the phone app's agent-screen and screen-off switches."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    args = VD_OPS.get(req.match_info["op"])
    if not args:
        return web.json_response({"error": "not found"}, status=404)
    if not VDISPLAY.exists():
        return web.json_response({"installed": False, "error": "virtual display not installed on the PC"})
    try:
        body = await req.json() if req.can_read_body else {}
    except ValueError:
        body = {}
    sid = str((body or {}).get("session") or "")
    env = dict(os.environ)
    if re.fullmatch(r"[\w.:-]{1,160}", sid):          # each phone chat drives its own session's agent screen
        env["HERMES_VDISPLAY_SESSION"] = sid
    if req.match_info["op"] == "mode":   # agent screen resolution/refresh (same bounds as hermes-vdisplay MODE_LIMITS)
        b = body if isinstance(body, dict) else {}
        if any(k in b for k in ("w", "h", "hz")):
            try:
                w, h, hz = (int(b[k]) for k in ("w", "h", "hz"))
                if isinstance(b["w"], bool) or not (320 <= w <= 7680 and 240 <= h <= 4320 and 1 <= hz <= 500):
                    raise ValueError
            except (KeyError, TypeError, ValueError):
                return web.json_response({"ok": False, "error": "mode needs integer w (320..7680), h (240..4320), hz (1..500)"}, status=400)
            args = ["mode", f"{w}x{h}@{hz}"]
        else:
            args = ["mode"]
    disp = str((body or {}).get("display") or "")
    if req.match_info["op"] in ("dim", "undim") and disp:   # monitor power is global (SC_MONITORPOWER): no per-screen target
        return web.json_response({"ok": False, "error": "dim_is_global"}, status=400)
    if args[0] == "screen" and re.fullmatch(r"\\\\\.\\DISPLAY\d{1,3}", disp):   # per-screen screen off/on
        args = args + [disp]
    py = Path(sys.executable).with_name("python.exe")
    proc = await asyncio.create_subprocess_exec(str(py if py.exists() else sys.executable), "-I", str(VDISPLAY), *args, env=env,
                                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=NO_WINDOW)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), 90)
    except asyncio.TimeoutError:
        proc.kill()
        return web.json_response({"error": "timed out"}, status=504)
    try:
        res = json.loads(out.decode("utf-8", "replace") or "{}")
    except ValueError:
        res = {"ok": False, "error": "bad output from hermes-vdisplay"}
    if args[0] != "status":
        log.info("phone vdisplay %s -> %s", req.match_info["op"], res.get("ok"))
    return web.json_response(res)


_VK = {"ctrl": 0x11, "control": 0x11, "alt": 0x12, "shift": 0x10, "win": 0x5B, "esc": 0x1B, "escape": 0x1B, "tab": 0x09,
       "space": 0x20, "enter": 0x0D, "return": 0x0D, "backspace": 0x08, "delete": 0x2E, "del": 0x2E, "insert": 0x2D,
       "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
       "printscreen": 0x2C, "volumeup": 0xAF, "volumedown": 0xAE, "mute": 0xAD, "playpause": 0xB3, "nexttrack": 0xB0,
       "prevtrack": 0xB1, "launchapp1": 0xB6, "launchapp2": 0xB7}
_VK.update({f"f{i}": 0x6F + i for i in range(1, 25)})
_VK.update({c: ord(c.upper()) for c in "abcdefghijklmnopqrstuvwxyz0123456789"})
_EXT = {0x2E, 0x2D, 0x24, 0x23, 0x21, 0x22, 0x25, 0x26, 0x27, 0x28, 0x5B}


def _press_combo(codes):
    """Press the keys in order, release in reverse (a real key chord; hotkey tools such as vendor fan/performance apps see it)."""
    import ctypes
    u32 = ctypes.windll.user32
    for c in codes:
        u32.keybd_event(c, u32.MapVirtualKeyW(c, 0), 1 if c in _EXT else 0, 0)
        time.sleep(0.03)
    time.sleep(0.08)
    for c in reversed(codes):
        u32.keybd_event(c, u32.MapVirtualKeyW(c, 0), (1 if c in _EXT else 0) | 2, 0)
        time.sleep(0.02)


async def pc_keys(req: web.Request):
    """POST /pc/keys {"keys": "ctrl+alt+f10"}: simulates that key chord on the PC (modifiers + at most one other key)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        body = await req.json()
    except ValueError:
        body = {}
    parts = [x.strip().lower() for x in str((body or {}).get("keys") or "").split("+") if x.strip()]
    if not 1 <= len(parts) <= 4 or any(x not in _VK for x in parts):
        return web.json_response({"ok": False, "error": "bad key combo"}, status=400)
    mods = {"ctrl", "control", "alt", "shift", "win"}
    if sum(1 for x in parts if x not in mods) > 1:
        return web.json_response({"ok": False, "error": "use modifiers plus one key"}, status=400)
    codes = [_VK[x] for x in parts if x in mods] + [_VK[x] for x in parts if x not in mods]
    await asyncio.get_running_loop().run_in_executor(None, _press_combo, codes)
    log.info("phone keys %s", "+".join(parts))
    return web.json_response({"ok": True, "keys": "+".join(parts)})


async def vdisplay_shot(req: web.Request):
    """POST /vdisplay/shot {"display": "<device name>"} -> image/jpeg of that screen (phone screen manager)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        body = await req.json()
    except ValueError:
        body = {}
    name = str((body or {}).get("display") or "")
    if not re.fullmatch(r"\\\\\.\\DISPLAY\d{1,3}", name) or not VDISPLAY.exists():
        return web.json_response({"error": "bad display"}, status=400)
    out = Path(tempfile.gettempdir()) / f"hermes-shot-{os.getpid()}-{time.time_ns()}.jpg"
    py = Path(sys.executable).with_name("python.exe")
    proc = await asyncio.create_subprocess_exec(str(py if py.exists() else sys.executable), "-I", str(VDISPLAY),
                                                "shot-display", name, str(out), stdout=subprocess.PIPE,
                                                stderr=subprocess.PIPE, creationflags=NO_WINDOW)
    try:
        _, err = await asyncio.wait_for(proc.communicate(), 60)
    except asyncio.TimeoutError:
        proc.kill()
        return web.json_response({"error": "timed out"}, status=504)
    if not out.exists():
        return web.json_response({"error": (err.decode("utf-8", "replace").strip().splitlines() or ["shot failed"])[-1]},
                                 status=500)
    data = out.read_bytes(); out.unlink(missing_ok=True)
    return web.Response(body=data, content_type="image/jpeg", headers={"Cache-Control": "no-store"})


ELEVATE = HERMES_HOME / "launchers" / "hermes-elevate.py"   # phone-approved elevation (pc/elevate)


async def _elevate_cli(*args):
    py = Path(sys.executable).with_name("python.exe")
    proc = await asyncio.create_subprocess_exec(str(py if py.exists() else sys.executable), "-I", str(ELEVATE), *args,
                                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=NO_WINDOW)
    out, _ = await asyncio.wait_for(proc.communicate(), 30)
    return json.loads(out.decode("utf-8", "replace") or "null")


_TABS: dict = {}   # device -> (last report time, [{"profile","id"}]): chats each phone currently has open as tabs
_TABS_TTL = 180


async def tabs_report(req: web.Request):
    """POST /tabs {device, tabs:[{profile,id}]}: a phone reports its open tabs (also an empty list when it closes them)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    import time
    try:
        body = await req.json()
        _TABS[str(body["device"])] = (time.time(), [t for t in body.get("tabs", []) if t.get("id")])
    except Exception as e:
        return web.json_response({"error": str(e)}, status=400)
    return web.json_response({"ok": True})


async def tabs_list(req: web.Request):
    """GET /tabs: every phone's open tabs (reports older than the TTL are dropped)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    import time
    now = time.time()
    for d in [d for d, (t, _) in _TABS.items() if now - t > _TABS_TTL]:
        _TABS.pop(d, None)
    return web.json_response([{"device": d, "profile": t.get("profile"), "id": t["id"]} for d, (_, tabs) in _TABS.items() for t in tabs])


REPLY_STATS = HERMES_HOME / "launchers" / "reply-stats.json"   # {session: {replyKey: [tokIn, tokOut, prefillTps, genTps]}} shared by every device
_STATS_LOCK = threading.Lock()


def _stats_load() -> dict:
    try:
        return json.loads(REPLY_STATS.read_text(encoding="utf-8"))
    except Exception:
        return {}


async def stats_get(req: web.Request):
    """GET /stats?session=<id>: the per-reply token/speed stats any device recorded for that session."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    with _STATS_LOCK:
        return web.json_response(_stats_load().get(req.query.get("session", ""), {}))


async def stats_put(req: web.Request):
    """POST /stats {session, stats:{replyKey:[4 numbers|null]}}: merge a device's measured stats (existing keys are kept)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        body = await req.json()
        sid = str(body["session"]); new = body["stats"]
        assert sid and isinstance(new, dict) and len(new) <= 500
        assert all(isinstance(v, list) and len(v) == 4 for v in new.values())
    except Exception:
        return web.json_response({"error": "bad request"}, status=400)
    with _STATS_LOCK:
        allst = _stats_load(); cur = allst.setdefault(sid, {})
        for k, v in new.items():
            cur.setdefault(k, v)
        while len(cur) > 300:
            cur.pop(next(iter(cur)))
        while len(allst) > 500:
            allst.pop(next(iter(allst)))
        tmp = REPLY_STATS.with_suffix(".tmp"); tmp.write_text(json.dumps(allst), encoding="utf-8"); os.replace(tmp, REPLY_STATS)
    return web.json_response({"ok": True})


async def elevate_pending(req: web.Request):
    """GET /elevate/pending: elevation requests the agent made, waiting for the phone's decision."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    if not ELEVATE.exists():
        return web.json_response([])
    try:
        return web.json_response(await _elevate_cli("pending") or [])
    except Exception as e:
        return web.json_response({"error": str(e)}, status=500)


async def elevate_decide(req: web.Request):
    """POST /elevate/approve/<id> | /elevate/deny/<id>"""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    op, rid = req.match_info["op"], req.match_info["id"]
    if op not in ("approve", "deny") or not re.fullmatch(r"[0-9a-f]{8}", rid) or not ELEVATE.exists():
        return web.json_response({"error": "not found"}, status=404)
    try:
        res = await _elevate_cli(op, rid)
    except Exception as e:
        return web.json_response({"error": str(e)}, status=500)
    log.info("phone elevate %s %s -> %s", op, rid, (res or {}).get("ok"))
    return web.json_response(res or {"ok": False})


OUTBOX = HERMES_HOME / "launchers" / "phone-outbox"   # files the agent sends to the phone (send-to-phone.py)
SAFE_NAME = re.compile(r'[^\x00-\x1f<>:"/\\|?*\s.][^\x00-\x1f<>:"/\\|?*]{0,200}')   # Unicode names allowed

def root_session(sid, home):
    """A sub-agent's session id -> the dispatching (root) session id, via parent_session_id in the profiles' state.db files.
    Unknown ids and any error return the id unchanged."""
    import sqlite3
    dbs = [home / "state.db"] + sorted((home / "profiles").glob("*/state.db"))
    for _ in range(8):
        parent = None
        for db in dbs:
            try:
                c = sqlite3.connect("file:" + str(db).replace("\\", "/") + "?mode=ro", uri=True, timeout=2)
                try:
                    row = c.execute("select parent_session_id from sessions where id = ?", (sid,)).fetchone()
                finally:
                    c.close()
            except Exception:
                continue
            if row and row[0]:
                parent = row[0]
                break
        if not parent or parent == sid:
            break
        sid = parent
    return sid


def _authed(req):
    return _auth_id(req) is not None


def _outbox_files():
    OUTBOX.mkdir(parents=True, exist_ok=True)
    files = [f for f in OUTBOX.iterdir() if f.is_file() and SAFE_NAME.fullmatch(f.name) and not f.name.endswith((".session", ".anchor"))]
    files.sort(key=lambda f: f.stat().st_mtime, reverse=True)
    out = []
    for f in files:
        side = f.with_name(f.name + ".session")
        sess = re.sub(r"[^A-Za-z0-9_\-]", "", side.read_text(encoding="utf-8").strip()) if side.is_file() else ""
        if sess:
            sess = root_session(sess, HERMES_HOME)   # sub-agent session -> its dispatcher's chat
        anc = f.with_name(f.name + ".anchor")
        try:
            anchor = int(anc.read_text(encoding="utf-8").strip()) if anc.is_file() else 0
        except ValueError:
            anchor = 0
        out.append({"name": f.name, "size": f.stat().st_size, "time": int(f.stat().st_mtime), "session": sess, "anchor": anchor})
    return out


async def outbox_list(req: web.Request):
    """GET /outbox?wait=N&known=k1,k2: files waiting for the phone (put there by send-to-phone.py).

    With `known` (keys "name|time" the phone already has) it long-polls: returns as soon as a file
    the phone doesn't know yet appears, or after `wait` seconds (max 30) with the current list."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        wait = min(max(int(req.query.get("wait", "0")), 0), 30)
    except ValueError:
        wait = 0
    known = set(filter(None, req.query.get("known", "").split(",")))
    loop = asyncio.get_running_loop()
    deadline = loop.time() + wait
    while True:
        files = await _io(_outbox_files)
        if any(f"{x['name']}|{x['time']}" not in known for x in files) or loop.time() >= deadline:
            break
        await asyncio.sleep(1)
    return web.json_response({"files": files})


async def outbox_send(req: web.Request):
    """POST /outbox/send {path, session}: an agent reply said "MEDIA:<path>": copy that PC file into the outbox
    (same as send-to-phone.py) so the phone shows it in the chat."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        body = await req.json()
        src = Path(str(body.get("path", ""))).expanduser()
        sess = re.sub(r"[^A-Za-z0-9_\-]", "", str(body.get("session", "")))
        anchor = int(body.get("ts") or 0)   # ms timestamp of the reply that said MEDIA: the card is shown right after it
    except Exception:
        return web.json_response({"error": "bad request"}, status=400)

    def work():
        import shutil
        if not src.is_file():
            return None, "not a file"
        if src.stat().st_size > 500 * 1024 * 1024:
            return None, "file is over 500 MB"
        OUTBOX.mkdir(parents=True, exist_ok=True)
        base = re.sub(r'[\x00-\x1f<>:"/\\|?*]', "_", src.name.strip())[:150].strip(" .") or "file"
        if base.endswith(".session"):
            base += "_"
        stem, suf = os.path.splitext(base)
        dst, n = OUTBOX / base, 2
        while dst.exists():
            dst = OUTBOX / f"{stem} ({n}){suf}"
            n += 1
        shutil.copyfile(src, dst)
        if sess:
            dst.with_name(dst.name + ".session").write_text(sess, encoding="utf-8")
        if anchor > 0:
            dst.with_name(dst.name + ".anchor").write_text(str(anchor), encoding="utf-8")
        return dst.name, None

    name, err = await _io(work)
    if err:
        return web.json_response({"error": err}, status=404)
    return web.json_response({"ok": True, "name": name})


async def outbox_item(req: web.Request):
    """GET /outbox/<name> downloads a file; DELETE removes it once the phone has saved it."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    name = req.match_info["name"]
    if not SAFE_NAME.fullmatch(name):
        return web.json_response({"error": "bad name"}, status=400)
    f = OUTBOX / name
    if not await _io(f.is_file) or name.endswith(".session"):
        return web.json_response({"error": "not found"}, status=404)
    if req.method == "DELETE":
        await _io(lambda: (f.unlink(), f.with_name(name + ".session").unlink(missing_ok=True), f.with_name(name + ".anchor").unlink(missing_ok=True)))
        return web.json_response({"ok": True})
    return web.FileResponse(f, headers={"Content-Disposition": f'attachment; filename="{name}"', "Cache-Control": "no-store"})


# ---------------------------------------------------------------- phone -> PC uploads (any size, chunked, resumable)
INBOX = Path(os.environ.get("RELAY_INBOX") or HERMES_HOME / "inbox")          # <inbox>/<yyyy-mm-dd>/<name>; the agent reads these PC paths
UPLOADS = {}                           # id -> {"part","final","size","got":{offset: length}}
UP_LOCK = threading.Lock()
BAD_CHARS = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
WIN_RESERVED = re.compile(r"(?i)^(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?$")


def _clean_name(name):
    name = BAD_CHARS.sub("_", os.path.basename(str(name).replace("\\", "/"))).strip(" .") or "file"
    if WIN_RESERVED.match(name):
        name = "_" + name
    stem, dot, ext = name.rpartition(".")
    return name[:150] if not dot or not stem else stem[:150 - len(ext) - 1] + "." + ext[:20]


def _upload_init(name, size):
    day = INBOX / time.strftime("%Y-%m-%d")
    day.mkdir(parents=True, exist_ok=True)
    base = _clean_name(name)
    stem, dot, ext = base.rpartition(".")
    if not dot or not stem:
        stem, ext = base, ""
    for n in range(0, 10000):
        cand = base if n == 0 else f"{stem} ({n}){'.' + ext if ext else ''}"
        final = day / cand
        part = day / (cand + ".part")
        if final.exists():
            continue
        try:
            with open(part, "xb") as f:      # exclusive create: reserves the name, never overwrites
                if size:
                    f.truncate(size)
        except FileExistsError:
            continue
        uid = os.urandom(12).hex()
        with UP_LOCK:
            UPLOADS[uid] = {"part": part, "final": final, "size": size, "got": {}}
        return uid
    raise OSError("no free name")


def _write_at(part, offset, data):
    with open(part, "r+b") as f:
        f.seek(offset)
        f.write(data)


async def upload_init(req: web.Request):
    """POST /upload/init {name,size} -> {id, chunk}"""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        b = await req.json()
        name, size = str(b["name"]), int(b["size"])
        if size < 0:
            raise ValueError
    except Exception:
        return web.json_response({"error": "bad request"}, status=400)
    uid = await _io(_upload_init, name, size)
    return web.json_response({"id": uid, "chunk": 4 * 1024 * 1024})


async def upload_chunk(req: web.Request):
    """PUT /upload/<id>?offset=N (body = bytes, streamed) writes a chunk; GET /upload/<id> lists received chunks (resume)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    u = UPLOADS.get(req.match_info["id"])
    if not u:
        return web.json_response({"error": "unknown upload"}, status=404)
    if req.method == "GET":
        return web.json_response({"size": u["size"], "got": [[o, n] for o, n in sorted(u["got"].items())]})
    try:
        off = int(req.query["offset"])
    except Exception:
        return web.json_response({"error": "bad offset"}, status=400)
    pos = off
    async for data in req.content.iter_chunked(1 << 20):
        if pos + len(data) > u["size"] or off < 0:
            return web.json_response({"error": "out of range"}, status=416)
        await _io(_write_at, u["part"], pos, data)
        pos += len(data)
    if pos > off:
        u["got"][off] = pos - off
    return web.json_response({"ok": True, "written": pos - off})


async def upload_done(req: web.Request):
    """POST /upload/<id>/done -> {path}; fails with 409 (and the missing ranges) unless every byte arrived."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    uid = req.match_info["id"]
    u = UPLOADS.get(uid)
    if not u:
        return web.json_response({"error": "unknown upload"}, status=404)
    end = 0
    for o, n in sorted(u["got"].items()):
        if o > end:
            break
        end = max(end, o + n)
    if end != u["size"]:
        return web.json_response({"error": "incomplete", "have": end, "size": u["size"]}, status=409)
    await _io(os.replace, u["part"], u["final"])
    UPLOADS.pop(uid, None)
    log.info("upload saved %s (%d bytes)", u["final"], u["size"])
    return web.json_response({"path": str(u["final"]), "size": u["size"]})


# ---------------------------------------------------------------- context / compression settings (all profiles)
CTX_KEYS = {   # phone field -> (config.yaml path, type)
    "compression_model": (("auxiliary", "compression", "model"), str),
    "compression_provider": (("auxiliary", "compression", "provider"), str),
    "context_length": (("model", "context_length"), int),
    "threshold": (("compression", "threshold"), float),
    "target_ratio": (("compression", "target_ratio"), float),
    "protect_last_n": (("compression", "protect_last_n"), int),
}


def _profile_homes():
    homes = {"default": HERMES_HOME}
    pd = HERMES_HOME / "profiles"
    if pd.is_dir():
        for d in sorted(pd.iterdir()):
            if (d / "config.yaml").is_file() and profile_ok(d.name):
                homes[d.name] = d
    return homes


def _yaml():
    from ruamel.yaml import YAML
    y = YAML(); y.preserve_quotes = True; y.width = 4096
    return y


def _ctx_read(home):
    try:
        data = _yaml().load((home / "config.yaml").read_text(encoding="utf-8")) or {}
    except Exception:
        return {}
    out = {}
    for k, (path, _t) in CTX_KEYS.items():
        v = data
        for part in path:
            v = v.get(part) if hasattr(v, "get") else None
        out[k] = v if isinstance(v, (int, float, str)) and not isinstance(v, bool) else None
    return out


def _ctx_state():
    per = {name: _ctx_read(h) for name, h in _profile_homes().items()}
    base = per.get("default") or {}
    return {"settings": base, "profiles": list(per), "differs": [n for n, v in per.items() if v != base]}


def _ctx_write(values):
    """Write the given settings into every profile's config.yaml (round-trip: comments and order kept)."""
    y = _yaml()
    for name, home in _profile_homes().items():
        f = home / "config.yaml"
        data = y.load(f.read_text(encoding="utf-8")) or {}
        for k, v in values.items():
            path, _t = CTX_KEYS[k]
            node = data
            for part in path[:-1]:
                if not hasattr(node.get(part), "get"):
                    node[part] = {}
                node = node[part]
            if v is None:
                node.pop(path[-1], None)
            else:
                node[path[-1]] = v
        tmp = f.with_name(f.name + ".phone.tmp")
        with open(tmp, "w", encoding="utf-8") as fh:
            y.dump(data, fh)
        os.replace(tmp, f)
        log.info("phone set context settings for profile %s: %s", name, sorted(values))


async def config_context(req: web.Request):
    """GET /config/context -> current settings; POST {field: value|null} writes them into every profile and
    answers with what the PC now has (the phone shows only that)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    if req.method == "POST":
        try:
            body = await req.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        vals = {}
        for k, v in (body or {}).items():
            if k not in CTX_KEYS:
                continue
            t = CTX_KEYS[k][1]
            if v is None or v == "":
                vals[k] = None; continue
            try:
                v = t(v)
            except (TypeError, ValueError):
                return web.json_response({"error": f"bad value for {k}"}, status=400)
            if (k in ("threshold", "target_ratio") and not 0 < v <= 1) or \
                    (k == "context_length" and not 1024 <= v <= 10_000_000) or (k == "protect_last_n" and not 0 <= v <= 500):
                return web.json_response({"error": f"{k} out of range"}, status=400)
            vals[k] = v
        try:
            await asyncio.get_running_loop().run_in_executor(_IO_POOL, _ctx_write, vals)
        except Exception as e:
            log.warning("context settings write failed: %s", e)
            return web.json_response({"error": f"write failed: {e}"}, status=500)
    return web.json_response(await asyncio.get_running_loop().run_in_executor(_IO_POOL, _ctx_state))


# ---------------------------------------------------------------- advanced delegation settings (all profiles)
# Only these four delegation.* keys; names/meaning checked against the installed Hermes delegate_tool_config.py.
DELEG_KEYS = {"max_concurrent_children": int, "max_spawn_depth": int, "child_timeout_seconds": float, "reasoning_effort": str}
DELEG_EFFORTS = ("none", "minimal", "low", "medium", "high", "xhigh", "max")


def _deleg_read(home):
    try:
        data = _yaml().load((home / "config.yaml").read_text(encoding="utf-8")) or {}
    except Exception:
        return {}
    sec = data.get("delegation") if hasattr(data, "get") else None
    out = {}
    for k in DELEG_KEYS:
        v = sec.get(k) if hasattr(sec, "get") else None
        out[k] = v if isinstance(v, (int, float, str)) and not isinstance(v, bool) else None
    return out


def _deleg_state():
    per = {name: _deleg_read(h) for name, h in _profile_homes().items()}
    base = per.get("default") or {}
    return {"settings": base, "profiles": list(per), "differs": [n for n, v in per.items() if v != base]}


def _deleg_write(values):
    """Write the given delegation.* values into every profile's config.yaml (None removes the key)."""
    y = _yaml()
    for name, home in _profile_homes().items():
        f = home / "config.yaml"
        data = y.load(f.read_text(encoding="utf-8")) or {}
        if not hasattr(data.get("delegation"), "get"):
            data["delegation"] = {}
        sec = data["delegation"]
        for k, v in values.items():
            if v is None:
                sec.pop(k, None)
            else:
                sec[k] = v
        tmp = f.with_name(f.name + ".phone.tmp")
        with open(tmp, "w", encoding="utf-8") as fh:
            y.dump(data, fh)
        os.replace(tmp, f)
        log.info("phone set delegation settings for profile %s: %s", name, sorted(values))


async def config_delegation(req: web.Request):
    """GET /config/delegation -> current values; POST {field: value|null} writes them into every profile."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    if req.method == "POST":
        try:
            body = await req.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        vals = {}
        for k, v in (body or {}).items():
            if k not in DELEG_KEYS:
                continue
            if v is None or v == "":
                vals[k] = None
                continue
            if k == "reasoning_effort":
                if str(v) not in DELEG_EFFORTS:
                    return web.json_response({"error": f"bad value for {k}"}, status=400)
                vals[k] = str(v)
                continue
            try:
                v = DELEG_KEYS[k](v)
            except (TypeError, ValueError):
                return web.json_response({"error": f"bad value for {k}"}, status=400)
            if (k == "max_concurrent_children" and not 1 <= v <= 100) or \
                    (k == "max_spawn_depth" and not 1 <= v <= 10) or \
                    (k == "child_timeout_seconds" and not 0 < v <= 86400):
                return web.json_response({"error": f"{k} out of range"}, status=400)
            vals[k] = v
        try:
            await asyncio.get_running_loop().run_in_executor(_IO_POOL, _deleg_write, vals)
        except Exception as e:
            log.warning("delegation settings write failed: %s", e)
            return web.json_response({"error": f"write failed: {e}"}, status=500)
    return web.json_response(await asyncio.get_running_loop().run_in_executor(_IO_POOL, _deleg_state))


# ---------------------------------------------------------------- advanced delegation: mode + routes (per profile)
# The plugin's delegation.backend and delegation.backends.{model_map,profile_routes} keys (advanced-delegation v1.2.0).
# Writes touch only those keys of the chosen profile (or every profile with "all_profiles": true); ruamel round-trips
# the file so comments and other settings survive. Route checks run the plugin's own store.validate_route in the
# hermes-agent venv (same answers as the plugin); if that cannot run, only the structural checks below apply.
ADV_MODES = ("default", "model_map", "profile_routes")
ADV_ROUTE_TEXT = ("name", "description", "provider", "base_url", "model", "api_key", "api_mode", "reasoning_effort", "service_tier")
ADV_EFFORTS = ("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
ADV_TIERS = ("normal", "fast", "ultrafast")
ADV_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
ADV_AGENT = HERMES_HOME / "hermes-agent"
ADV_PY = ADV_AGENT / "venv" / "Scripts" / "python.exe"
ADV_PLUGIN = HERMES_HOME / "plugins" / "advanced-delegation"
ADV_VALIDATE = (
    "import json, sys\n"
    "sys.path.insert(0, sys.argv[1]); sys.path.insert(0, sys.argv[2])\n"
    "import store\n"
    "routes, others, out = json.load(sys.stdin), [], []\n"
    "for r in routes:\n"
    "    out.extend(f\"{r.get('name')}: {p}\" for p in store.validate_route(r, others))\n"
    "    others.append(r)\n"
    "print(json.dumps(out))\n"
)


def _adv_plugin_problems(home, routes):
    """The plugin's validate_route problems for ``routes`` under profile ``home`` ([] = clean); None when it cannot run."""
    if not routes:
        return []
    if not (ADV_PY.is_file() and (ADV_PLUGIN / "store.py").is_file()):
        return None
    env = {**os.environ, "HERMES_HOME": str(home)}
    try:
        r = subprocess.run([str(ADV_PY), "-I", "-c", ADV_VALIDATE, str(ADV_AGENT), str(ADV_PLUGIN)],
                           input=json.dumps(routes), capture_output=True, text=True, encoding="utf-8",
                           timeout=60, env=env, cwd=str(ADV_AGENT),
                           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except (OSError, subprocess.SubprocessError) as e:
        log.warning("plugin route check could not run: %s", e)
        return None
    if r.returncode != 0:
        log.warning("plugin route check failed: %s", (r.stderr or "")[-400:])
        return None
    try:
        return [str(p) for p in json.loads(r.stdout.strip().splitlines()[-1])]
    except (ValueError, IndexError):
        return None


def _adv_clean(body, homes):
    """Structural checks on a phone POST. Returns (clean, error); clean = mode, options, option_default, profiles, profile_default."""
    if not isinstance(body, dict):
        return None, "bad request"
    mode = body.get("mode")
    if mode not in ADV_MODES:
        return None, "bad mode"
    mm, pr = body.get("model_map") or {}, body.get("profile_routes") or {}
    if not isinstance(mm, dict) or not isinstance(pr, dict):
        return None, "bad model_map or profile_routes"
    raw_opts, raw_profs = mm.get("options") or [], pr.get("profiles") or []
    if not isinstance(raw_opts, list) or not isinstance(raw_profs, list) or len(raw_opts) > 50 or len(raw_profs) > 50:
        return None, "bad route list"
    options, names = [], []
    for raw in raw_opts:
        if not isinstance(raw, dict):
            return None, "bad model route"
        route = {k: v for k, v in raw.items() if v is not None}
        for k in ADV_ROUTE_TEXT:
            if route.get(k) is None:
                route.pop(k, None)
                continue
            if not isinstance(route[k], str):
                return None, f"bad value for route field {k}"
            v = route[k].strip() if k in ("api_key", "base_url") else " ".join(route[k].split())
            if v:
                route[k] = v
            else:
                route.pop(k)
        name = route.get("name", "")
        if not ADV_NAME_RE.match(name):
            return None, f"route name {name!r}: letters, digits, '.', '_' or '-' (no spaces), starting with a letter or digit"
        if name in names:
            return None, f"two routes are named {name!r}"
        if not route.get("description"):
            return None, f"route {name}: needs a one-line description"
        if not route.get("model"):
            return None, f"route {name}: needs a model"
        if not (route.get("provider") or route.get("base_url")):
            return None, f"route {name}: needs a provider or a base_url"
        if route.get("reasoning_effort") and route["reasoning_effort"] not in ADV_EFFORTS:
            return None, f"route {name}: unknown reasoning effort {route['reasoning_effort']!r}"
        if route.get("service_tier") and route["service_tier"] not in ADV_TIERS:
            return None, f"route {name}: unknown speed tier {route['service_tier']!r}"
        if route.get("daybreak") not in (None, True, False):
            return None, f"route {name}: daybreak must be true or false"
        names.append(name)
        options.append(route)
    option_default = mm.get("default") or ""
    if not isinstance(option_default, str):
        return None, "bad model route default"
    option_default = " ".join(option_default.split())
    if option_default and option_default not in names:
        return None, f"default {option_default!r} is not one of the model routes"
    profiles, pnames = [], []
    for raw in raw_profs:
        if not isinstance(raw, dict) or not isinstance(raw.get("name"), str):
            return None, "bad profile entry"
        pname = raw["name"].strip()
        if pname not in homes:
            return None, f"unknown profile {pname!r}"
        if pname in pnames:
            return None, f"profile {pname!r} is listed twice"
        desc = raw.get("description") or ""
        if not isinstance(desc, str):
            return None, f"bad description for profile {pname}"
        profiles.append({"name": pname, "description": " ".join(desc.split())[:200]})
        pnames.append(pname)
    profile_default = pr.get("default") or ""
    if not isinstance(profile_default, str):
        return None, "bad profile default"
    profile_default = profile_default.strip()
    if profile_default and profile_default not in pnames:
        return None, f"default profile {profile_default!r} is not one of the profile routes"
    if mode == "model_map" and not options:
        return None, "Add at least one model route, or choose Default."
    if mode == "profile_routes" and not profiles:
        return None, "Check at least one profile, or choose Default."
    return {"mode": mode, "options": options, "option_default": option_default,
            "profiles": profiles, "profile_default": profile_default}, ""


def _adv_set_default(block, value):
    if value:
        block["default"] = value
    elif "default" in block:
        block["default"] = ""  # blank, never removed (the plugin's own writer refuses dropped keys)


def _adv_write(name, home, clean):
    y = _yaml()
    y.indent(mapping=2, sequence=4, offset=2)  # the layout the user's config.yaml already has: a no-op for untouched keys
    f = home / "config.yaml"
    data = y.load(f.read_text(encoding="utf-8")) or {}
    if not hasattr(data.get("delegation"), "get"):
        data["delegation"] = {}
    sec = data["delegation"]
    sec["backend"] = clean["mode"]
    if not hasattr(sec.get("backends"), "get"):
        sec["backends"] = {}
    backends = sec["backends"]
    for key in ("model_map", "profile_routes"):
        if not hasattr(backends.get(key), "get"):
            backends[key] = {}
    mm, pr = backends["model_map"], backends["profile_routes"]
    mm["options"] = clean["options"]
    _adv_set_default(mm, clean["option_default"])
    pr["profiles"] = clean["profiles"]
    _adv_set_default(pr, clean["profile_default"])
    tmp = f.with_name(f.name + ".phone.tmp")
    with open(tmp, "w", encoding="utf-8") as fh:
        y.dump(data, fh)
    os.replace(tmp, f)
    log.info("phone set advanced delegation for profile %s: mode %s", name, clean["mode"])


def _adv_state(name, home, names):
    try:
        data = _yaml().load((home / "config.yaml").read_text(encoding="utf-8")) or {}
    except Exception:
        data = {}
    sec = data.get("delegation") if hasattr(data, "get") else None
    sec = sec if hasattr(sec, "get") else {}
    backend = sec.get("backend")
    backends = sec.get("backends")
    backends = backends if hasattr(backends, "get") else {}
    mm = backends.get("model_map")
    mm = mm if hasattr(mm, "get") else {}
    pr = backends.get("profile_routes")
    pr = pr if hasattr(pr, "get") else {}
    options = [dict(o) for o in (mm.get("options") or []) if hasattr(o, "get")]
    profs = [dict(p) for p in (pr.get("profiles") or []) if hasattr(p, "get")]
    mdef, pdef = mm.get("default"), pr.get("default")
    return {
        "profile": name,
        "mode": backend.strip().lower() if isinstance(backend, str) and backend.strip() else "default",
        "model_map": {"options": options, "default": mdef if isinstance(mdef, str) else ""},
        "profile_routes": {"profiles": [{"name": str(p.get("name") or ""), "description": str(p.get("description") or "")}
                                        for p in profs],
                           "default": pdef if isinstance(pdef, str) else ""},
        "others": [n for n in names if n != name],
        "efforts": list(ADV_EFFORTS),
    }


async def config_delegation_advanced(req: web.Request):
    """GET /config/delegation/advanced?profile=NAME -> that profile's mode and routes. POST the same shape to write it
    ("all_profiles": true writes every profile); the answer is the re-read state of NAME."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    loop = asyncio.get_running_loop()
    homes = await loop.run_in_executor(_IO_POOL, _profile_homes)
    name = (req.query.get("profile") or "default").strip() or "default"
    if name not in homes:
        return web.json_response({"error": "unknown profile"}, status=404)
    if req.method == "POST":
        try:
            body = await req.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        clean, err = _adv_clean(body, homes)
        if err:
            return web.json_response({"error": err}, status=400)
        targets = dict(homes) if body.get("all_profiles") is True else {name: homes[name]}

        def apply():
            for pname, home in targets.items():
                probs = _adv_plugin_problems(home, clean["options"])
                if probs:
                    return f"{pname}: " + " ".join(probs)
            for pname, home in targets.items():
                _adv_write(pname, home, clean)
            return None

        try:
            problem = await loop.run_in_executor(_IO_POOL, apply)
        except Exception as e:
            log.warning("advanced delegation write failed: %s", e)
            return web.json_response({"error": f"write failed: {e}"}, status=500)
        if problem:
            return web.json_response({"error": problem}, status=400)
    return web.json_response(await loop.run_in_executor(_IO_POOL, _adv_state, name, homes[name], list(homes)))


# ---------------------------------------------------------------- model settings (all profiles)# ---------------------------------------------------------------- model settings (all profiles)
# main -> model.default / model.provider; delegation -> delegation.model / delegation.provider;
# auxiliary.<task> -> auxiliary.<task>.model/provider, tasks = whatever the config.yaml auxiliary section holds.
MODEL_PATHS = {
    "main": {"model": ("model", "default"), "provider": ("model", "provider"), "reasoning_effort": ("agent", "reasoning_effort")},
    "delegation": {"model": ("delegation", "model"), "provider": ("delegation", "provider"), "reasoning_effort": ("delegation", "reasoning_effort")},
}


def _model_read(home):
    try:
        data = _yaml().load((home / "config.yaml").read_text(encoding="utf-8")) or {}
    except Exception:
        return {}
    out = {"main": {}, "delegation": {}, "auxiliary": {}}
    for slot, paths in MODEL_PATHS.items():
        for field, path in paths.items():
            v = data
            for part in path:
                v = v.get(part) if hasattr(v, "get") else None
            out[slot][field] = v if isinstance(v, str) else None
    aux = data.get("auxiliary") if hasattr(data, "get") else None
    if hasattr(aux, "get"):
        for task, sub in aux.items():
            if hasattr(sub, "get"):
                out["auxiliary"][task] = {
                    "model": sub.get("model") if isinstance(sub.get("model"), str) else None,
                    "provider": sub.get("provider") if isinstance(sub.get("provider"), str) else None,
                    "reasoning_effort": sub.get("reasoning_effort") if isinstance(sub.get("reasoning_effort"), str) else None,
                }
            else:
                out["auxiliary"][task] = {"model": None, "provider": None, "reasoning_effort": None}
    return out


def _model_state(profile="default"):
    per = {name: _model_read(h) for name, h in _profile_homes().items()}
    base = per.get(profile) or per.get("default") or {}
    return {"settings": base, "profile": profile if profile in per else "default", "profiles": list(per), "differs": [n for n, v in per.items() if v != base]}


def _model_write(body, only=None):
    y = _yaml()
    for name, home in _profile_homes().items():
        if only is not None and name != only:
            continue
        f = home / "config.yaml"
        data = y.load(f.read_text(encoding="utf-8")) or {}
        for slot, paths in MODEL_PATHS.items():
            spec = (body or {}).get(slot)
            if not hasattr(spec, "get"):
                continue
            for field, path in paths.items():
                if field not in spec:
                    continue
                v = spec[field]
                node = data
                for part in path[:-1]:
                    if not hasattr(node.get(part), "get"):
                        node[part] = {}
                    node = node[part]
                if v in (None, ""):
                    node.pop(path[-1], None)
                else:
                    node[path[-1]] = v
        aux = (body or {}).get("auxiliary")
        if hasattr(aux, "get"):
            node = data.get("auxiliary")
            if not hasattr(node, "get"):
                node = {}
                data["auxiliary"] = node
            for task, spec in aux.items():
                if not hasattr(spec, "get"):
                    continue
                sub = node.get(task)
                if not hasattr(sub, "get"):
                    sub = {}
                    node[task] = sub
                for field in ("model", "provider", "reasoning_effort"):
                    if field not in spec:
                        continue
                    v = spec[field]
                    if v in (None, ""):
                        sub.pop(field, None)
                    else:
                        sub[field] = v
        tmp = f.with_name(f.name + ".phone.tmp")
        with open(tmp, "w", encoding="utf-8") as fh:
            y.dump(data, fh)
        os.replace(tmp, f)
        log.info("phone set models for profile %s", name)


def _validate_models(body):
    for slot in ("main", "delegation"):
        spec = body.get(slot)
        if spec is None:
            continue
        if not isinstance(spec, dict):
            return f"bad {slot}"
        for field in ("model", "provider", "reasoning_effort"):
            if field in spec and spec[field] is not None and not isinstance(spec[field], str):
                return f"bad value for {slot}.{field}"
    aux = body.get("auxiliary")
    if aux is not None:
        if not isinstance(aux, dict):
            return "bad auxiliary"
        for task, spec in aux.items():
            if not isinstance(spec, dict):
                return f"bad auxiliary.{task}"
            for field in ("model", "provider", "reasoning_effort"):
                if field in spec and spec[field] is not None and not isinstance(spec[field], str):
                    return f"bad value for auxiliary.{task}.{field}"
    return None


async def config_models(req: web.Request):
    """GET /config/models -> current models; POST writes them into every profile and answers with the re-read state."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    prof = (req.query.get("profile") or "default").strip() or "default"
    if req.method == "POST":
        try:
            body = await req.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"error": "bad request"}, status=400)
        err = _validate_models(body)
        if err:
            return web.json_response({"error": err}, status=400)
        only = None if body.get("all_profiles") is True else prof
        if only is not None and only not in _profile_homes():
            return web.json_response({"error": f"unknown profile {only}"}, status=400)
        try:
            await asyncio.get_running_loop().run_in_executor(_IO_POOL, _model_write, body, only)
        except Exception as e:
            log.warning("models write failed: %s", e)
            return web.json_response({"error": f"write failed: {e}"}, status=500)
    return web.json_response(await asyncio.get_running_loop().run_in_executor(_IO_POOL, _model_state, prof))


# ---------------------------------------------------------------- PC stats (CPU / memory / GPU, sampled in a thread)
class _FILETIME(ctypes.Structure):
    _fields_ = [("dwLowDateTime", wintypes.DWORD), ("dwHighDateTime", wintypes.DWORD)]


class _MEMORYSTATUSEX(ctypes.Structure):
    _fields_ = [
        ("dwLength", wintypes.DWORD),
        ("dwMemoryLoad", wintypes.DWORD),
        ("ullTotalPhys", ctypes.c_ulonglong),
        ("ullAvailPhys", ctypes.c_ulonglong),
        ("ullTotalPageFile", ctypes.c_ulonglong),
        ("ullAvailPageFile", ctypes.c_ulonglong),
        ("ullTotalVirtual", ctypes.c_ulonglong),
        ("ullAvailVirtual", ctypes.c_ulonglong),
        ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
    ]


class _PDH_FMT_COUNTERVALUE(ctypes.Structure):
    _fields_ = [("CStatus", wintypes.DWORD), ("doubleValue", ctypes.c_double)]


class _PDH_FMT_COUNTERVALUE_ITEM(ctypes.Structure):
    _fields_ = [("szName", ctypes.c_void_p), ("FmtValue", _PDH_FMT_COUNTERVALUE)]


def _ft_val(v):
    return (int(v.dwHighDateTime) << 32) | int(v.dwLowDateTime)


def _read_system_times():
    idle, kernel, user = _FILETIME(), _FILETIME(), _FILETIME()
    ctypes.windll.kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user))
    return _ft_val(idle), _ft_val(kernel), _ft_val(user)


def _gpu_nvidia():
    """[(name, util%)] per NVIDIA GPU via nvidia-smi, or []."""
    try:
        r = subprocess.run(["nvidia-smi", "--query-gpu=name,utilization.gpu", "--format=csv,noheader,nounits"],
                           capture_output=True, timeout=5, creationflags=NO_WINDOW)
        if r.returncode != 0:
            return []
        out = []
        for line in r.stdout.decode("utf-8", "replace").splitlines():
            n, _, v = line.rpartition(",")
            if re.fullmatch(r"\s*\d+(\.\d+)?\s*", v):
                out.append((n.strip(), float(v)))
        return out
    except Exception:
        return []


_GPU_NAMES = {}   # luid "0xHHHHHHHH_0xLLLLLLLL" (lower case) -> adapter description


def _load_gpu_names():
    """Adapter LUID -> name from HKLM\\SOFTWARE\\Microsoft\\DirectX (same LUIDs the GPU Engine counters use)."""
    _GPU_NAMES.clear()
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\DirectX")
        i = 0
        while True:
            try:
                sub = winreg.EnumKey(k, i); i += 1
            except OSError:
                break
            try:
                s = winreg.OpenKey(k, sub)
                desc = winreg.QueryValueEx(s, "Description")[0]
                luid = int(winreg.QueryValueEx(s, "AdapterLuid")[0])
                if "Basic Render" in desc:
                    continue
                _GPU_NAMES["0x%08x_0x%08x" % (luid >> 32, luid & 0xFFFFFFFF)] = desc
            except Exception:
                pass
    except Exception:
        pass


def _gpu_pdh():
    pdh = ctypes.windll.pdh
    PDH_FMT_DOUBLE = 0x00000200
    PDH_MORE_DATA = 0x800007D2
    query = ctypes.c_void_p()
    counter = ctypes.c_void_p()
    pdh.PdhOpenQueryW.argtypes = [ctypes.c_wchar_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    pdh.PdhOpenQueryW.restype = ctypes.c_long
    pdh.PdhAddEnglishCounterW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    pdh.PdhAddEnglishCounterW.restype = ctypes.c_long
    pdh.PdhAddCounterW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    pdh.PdhAddCounterW.restype = ctypes.c_long
    pdh.PdhCollectQueryData.argtypes = [ctypes.c_void_p]
    pdh.PdhCollectQueryData.restype = ctypes.c_long
    pdh.PdhGetFormattedCounterArrayW.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_ulong), ctypes.c_void_p]
    pdh.PdhGetFormattedCounterArrayW.restype = ctypes.c_long
    pdh.PdhCloseQuery.argtypes = [ctypes.c_void_p]
    pdh.PdhCloseQuery.restype = ctypes.c_long
    if pdh.PdhOpenQueryW(None, 0, ctypes.byref(query)) != 0:
        return None
    try:
        path = "\\GPU Engine(*)\\Utilization Percentage"
        r = pdh.PdhAddEnglishCounterW(query, path, 0, ctypes.byref(counter))
        if r != 0:
            r = pdh.PdhAddCounterW(query, path, 0, ctypes.byref(counter))
        if r != 0:
            return None
        pdh.PdhCollectQueryData(query)
        import time as _t
        _t.sleep(0.5)
        pdh.PdhCollectQueryData(query)
        size = ctypes.c_ulong(0)
        count = ctypes.c_ulong(0)
        r = pdh.PdhGetFormattedCounterArrayW(counter, PDH_FMT_DOUBLE, ctypes.byref(size), ctypes.byref(count), None)
        if (r & 0xFFFFFFFF) != PDH_MORE_DATA:
            return {}
        buf = ctypes.create_string_buffer(size.value)
        r = pdh.PdhGetFormattedCounterArrayW(counter, PDH_FMT_DOUBLE, ctypes.byref(size), ctypes.byref(count), buf)
        if r != 0:
            return None
        # per adapter (LUID): sum the instances of each engine type, report the busiest engine type (like Task Manager)
        per = {}
        step = ctypes.sizeof(_PDH_FMT_COUNTERVALUE_ITEM)
        for i in range(count.value):
            item = _PDH_FMT_COUNTERVALUE_ITEM.from_buffer(buf, i * step)
            if item.FmtValue.CStatus != 0 or not item.szName:
                continue
            name = ctypes.wstring_at(item.szName).lower()
            m = re.search(r"(luid_0x[0-9a-f]+_0x[0-9a-f]+).*?engtype_(\w+)", name)
            if m:
                d = per.setdefault(m.group(1)[5:], {})
                d[m.group(2)] = d.get(m.group(2), 0.0) + item.FmtValue.doubleValue
        return {l: round(min(max(e.values()), 100.0), 1) for l, e in per.items()}
    finally:
        pdh.PdhCloseQuery(query)


def _gpus():
    """Every real GPU as [{name, util}]: the GPU Engine counters list the live adapters (LUIDs), DirectX's registry names them.
    Basic Render Driver and adapters without a name (virtual displays) are skipped."""
    _load_gpu_names()
    try:
        per = _gpu_pdh() or {}
    except Exception:
        per = {}
    out = [{"name": _GPU_NAMES[l], "util": v} for l, v in per.items() if l in _GPU_NAMES]
    if not out:
        out = [{"name": n, "util": v} for n, v in _gpu_nvidia()]
    return out


STATS = {"cpu": None, "mem": None, "gpu": None, "gpus": [], "ts": 0}
_stats_prev = {"busy": 0, "total": 0, "have": False}


def _sample_once():
    idle, kernel, user = _read_system_times()
    busy = (kernel + user) - idle
    total = kernel + user
    cpu = None
    if _stats_prev["have"] and total > _stats_prev["total"]:
        d_busy = busy - _stats_prev["busy"]
        d_total = total - _stats_prev["total"]
        if d_total > 0:
            cpu = round(min(max(d_busy * 100.0 / d_total, 0.0), 100.0), 1)
    _stats_prev.update(busy=busy, total=total, have=True)
    mem = None
    m = _MEMORYSTATUSEX()
    m.dwLength = ctypes.sizeof(m)
    if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(m)):
        mem = round(float(m.dwMemoryLoad), 1)
    gpus = _gpus()
    STATS.update(cpu=cpu, mem=mem, gpu=(max(g["util"] for g in gpus) if gpus else None), gpus=gpus, ts=int(time.time() * 1000))


def _stats_loop():
    try:
        idle, kernel, user = _read_system_times()
        _stats_prev.update(busy=(kernel + user) - idle, total=kernel + user, have=True)
    except Exception:
        pass
    while True:
        try:
            _sample_once()
        except Exception:
            pass
        time.sleep(1)


def _lan_ips():
    """Private IPv4 addresses of this PC: the default-route adapter first, then the others (no Tailscale / CGNAT)."""
    import socket
    out = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.0.2.1", 9)); out.append(s.getsockname()[0]); s.close()
    except OSError:
        pass
    try:
        for ai in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            out.append(ai[4][0])
    except OSError:
        pass
    ok = lambda ip: re.match(r"^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)", ip)
    seen = []
    for ip in out:
        if ip and ok(ip) and ip not in seen:
            seen.append(ip)
    return seen


async def lan_info(req: web.Request):
    """GET /lan -> {ips: [...], port} (Bearer required): the phone picks the address on its own Wi-Fi subnet."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    return web.json_response({"ips": _lan_ips(), "port": PORT})


async def pc_stats(req: web.Request):
    """GET /pc/stats -> {cpu, mem, gpu, gpus, ts, power} from the 1 s sampler cache (Bearer required)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    body = dict(STATS)
    body["power"] = await _power_for_request()
    return web.json_response(body)


# ---- PC power estimate: "power" in GET /pc/stats + GET /pc/power/history (Bearer) ---------------------------------------
# Watts = sum of the readable parts only (shown as an estimate on the phone). Never extrapolated from CPU load.
# Sources, all shipped with Windows/drivers (no admin, no installs):
#   CPU package: \Energy Meter(RAPL_Package*_PKG)\Power in mW. Cores/PP0 are subsets of PKG, so they are not added.
#   DRAM:        \Energy Meter(RAPL_Package*_DRAM)\Power in mW, only when the CPU exposes it.
#   GPU:         nvidia-smi power.draw (NVIDIA only). AMD/Intel have no watt counter here, so nothing is faked.
#   Platform:    \Power Meter(*)\Power instances with a positive reading (0 = meter not present).
#   Battery:     not sampled (discharge rate is WMI-only and only meaningful on battery).
# Cost: one PDH query and one nvidia-smi call (4 s timeout, no shell) per tick. The thread ticks every POWER_INTERVAL s
# and only while a client polled in the last POWER_IDLE_S s, so an idle relay does no power work.
from collections import deque
POWER_INTERVAL = 3.0
POWER_IDLE_S = 60.0
POWER_HISTORY_S = 300
POWER_NOTE = "Estimate: sum of the readable parts only (CPU package, DRAM, NVIDIA GPU, platform meters). Not whole-system wall power."
_POWER_LOCK = threading.Lock()
_POWER_RING = deque(maxlen=int(POWER_HISTORY_S / POWER_INTERVAL))   # [{t (ms), watts}]
_POWER = {"seen": 0.0, "ts": 0, "last": None}   # seen: last poll time; ts: last tick (ms); last: power object


def _power_pdh(path):
    """[(instance lower-case, value)] of an English PDH counter path; [] when the counter does not exist."""
    pdh = ctypes.windll.pdh
    PDH_FMT_DOUBLE = 0x00000200
    PDH_MORE_DATA = 0x800007D2
    query = ctypes.c_void_p()
    counter = ctypes.c_void_p()
    pdh.PdhOpenQueryW.argtypes = [ctypes.c_wchar_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    pdh.PdhOpenQueryW.restype = ctypes.c_long
    pdh.PdhAddEnglishCounterW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    pdh.PdhAddEnglishCounterW.restype = ctypes.c_long
    pdh.PdhCollectQueryData.argtypes = [ctypes.c_void_p]
    pdh.PdhCollectQueryData.restype = ctypes.c_long
    pdh.PdhCloseQuery.argtypes = [ctypes.c_void_p]
    pdh.PdhCloseQuery.restype = ctypes.c_long
    if pdh.PdhOpenQueryW(None, 0, ctypes.byref(query)) != 0:
        return []
    try:
        if pdh.PdhAddEnglishCounterW(query, path, 0, ctypes.byref(counter)) != 0:
            return []
        pdh.PdhCollectQueryData(query)
        time.sleep(0.5)   # Energy Meter (RAPL) counters are energy deltas: they need two samples before a value exists
        pdh.PdhCollectQueryData(query)
        size = ctypes.c_ulong(0)
        count = ctypes.c_ulong(0)
        r = pdh.PdhGetFormattedCounterArrayW(counter, PDH_FMT_DOUBLE, ctypes.byref(size), ctypes.byref(count), None)
        if (r & 0xFFFFFFFF) != PDH_MORE_DATA or size.value == 0:
            return []
        buf = ctypes.create_string_buffer(size.value)
        if pdh.PdhGetFormattedCounterArrayW(counter, PDH_FMT_DOUBLE, ctypes.byref(size), ctypes.byref(count), buf) != 0:
            return []
        out = []
        step = ctypes.sizeof(_PDH_FMT_COUNTERVALUE_ITEM)
        for i in range(count.value):
            item = _PDH_FMT_COUNTERVALUE_ITEM.from_buffer(buf, i * step)
            if item.FmtValue.CStatus != 0 or not item.szName:
                continue
            out.append((ctypes.wstring_at(item.szName).lower(), float(item.FmtValue.doubleValue)))
        return out
    finally:
        pdh.PdhCloseQuery(query)


def _power_parts():
    """([parts], [missing reasons]). A failing source only adds its reason; nothing is estimated."""
    parts, missing = [], []
    try:
        rapl = _power_pdh("\\Energy Meter(*)\\Power")
    except Exception:
        rapl = []
    pkg = [(n, v) for n, v in rapl if re.fullmatch(r"rapl_package\d+_pkg", n) and v > 0]
    dram = [(n, v) for n, v in rapl if re.fullmatch(r"rapl_package\d+_dram", n) and v > 0]
    if not pkg:
        missing.append("CPU package: no Energy Meter RAPL PKG counter on this PC")
    for n, v in pkg:
        idx = re.search(r"\d+", n).group(0)
        parts.append({"name": "CPU package" if len(pkg) == 1 else "CPU package " + idx,
                      "watts": round(v / 1000.0, 1), "source": "Energy Meter RAPL PKG"})
    if not dram:
        missing.append("DRAM: no Energy Meter RAPL DRAM counter on this PC")
    for n, v in dram:
        idx = re.search(r"\d+", n).group(0)
        parts.append({"name": "DRAM" if len(dram) == 1 else "DRAM " + idx,
                      "watts": round(v / 1000.0, 1), "source": "Energy Meter RAPL DRAM"})
    try:
        meters = [(n, v) for n, v in _power_pdh("\\Power Meter(*)\\Power") if n != "_total" and v > 0]
    except Exception:
        meters = []
    if not meters:
        missing.append("platform power meter: no \\Power Meter reading above 0 on this PC")
    for n, v in meters:
        parts.append({"name": "Platform " + n, "watts": round(v / 1000.0, 1), "source": "Power Meter counter"})
    try:
        r = subprocess.run(["nvidia-smi", "--query-gpu=power.draw", "--format=csv,noheader,nounits"],
                           capture_output=True, timeout=4, creationflags=NO_WINDOW)
        draws = []
        if r.returncode == 0:
            for line in r.stdout.decode("utf-8", "replace").splitlines():
                if re.fullmatch(r"\s*\d+(\.\d+)?\s*", line):
                    draws.append(float(line))
        if draws:
            for i, w in enumerate(draws):
                parts.append({"name": "GPU" if len(draws) == 1 else "GPU %d" % i, "watts": round(w, 1),
                              "source": "nvidia-smi power.draw"})
        else:
            missing.append("GPU: nvidia-smi gave no power.draw (NVIDIA only; AMD/Intel have no watt counter here)")
    except (OSError, subprocess.SubprocessError):
        missing.append("GPU: nvidia-smi not found (NVIDIA only; AMD/Intel have no watt counter here)")
    missing.append("battery: not sampled (discharge rate needs WMI; only meaningful on battery)")
    return parts, missing


def _power_tick():
    """Samples every source once, stores the power object and (when there is a total) one history point."""
    with _POWER_LOCK:
        now_ms = int(time.time() * 1000)
        try:
            parts, missing = _power_parts()
        except Exception as e:
            parts, missing = [], ["power sampling failed: " + type(e).__name__]
        total = round(sum(p["watts"] for p in parts), 1) if parts else None
        _POWER["ts"] = now_ms
        _POWER["last"] = {"available": total is not None, "watts_total_estimate": total, "parts": parts,
                          "sources_missing": missing,
                          "note": POWER_NOTE if parts else "No power source is readable on this PC, so nothing is estimated."}
        if total is not None:
            _POWER_RING.append({"t": now_ms, "watts": total})


def _power_loop():
    """Background ticker: only while a client polled recently (POWER_IDLE_S), otherwise it just sleeps."""
    while True:
        try:
            if time.time() - _POWER["seen"] < POWER_IDLE_S:
                _power_tick()
        except Exception:
            pass
        time.sleep(POWER_INTERVAL)


async def _power_for_request():
    """Marks the poll as activity and refreshes the cache first when it is older than two ticks (first poll, after idle)."""
    _POWER["seen"] = time.time()
    if _POWER["last"] is None or time.time() * 1000 - _POWER["ts"] > 2 * POWER_INTERVAL * 1000:
        try:
            await asyncio.wait_for(asyncio.get_running_loop().run_in_executor(_IO_POOL, _power_tick), timeout=8)
        except Exception:
            pass
    return dict(_POWER["last"] or {"available": False, "watts_total_estimate": None, "parts": [],
                                   "sources_missing": ["power not sampled yet"], "note": POWER_NOTE})


async def pc_power_history(req: web.Request):
    """GET /pc/power/history -> [{t (ms), watts}] for the last POWER_HISTORY_S seconds (Bearer required)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    await _power_for_request()
    return web.json_response(list(_POWER_RING))





# ---- PC restart from the phone: POST /pc/restart/{gateway,relay,tray} (Bearer, no body) ---------------------------
# The answer {"ok": true} goes back first. A detached PowerShell helper (argument list, -EncodedCommand, no shell) then
# does what the tray's own menu does: gateway = `hermes gateway stop --all -y` + `gateway ensure`; relay = wait until the
# port is free, then start the relay with the tray's pythonw command; tray = stop the tray and its children like the
# tray's "Restart tray" item, then start the HermesAndroidTray task (the vbs when there is no task). For a relay restart
# this process exits 1 s after answering; its helper is already running and starts the new relay once the port is free.
# RELAY_RESTART_DRY_RUN=1 (tests) only builds the command line and starts nothing.
RESTART_DRY_RUN = os.environ.get("RELAY_RESTART_DRY_RUN") == "1"
RESTART_COOLDOWN = 15.0      # a second request for the same target within this many seconds gets 409
_RESTART_LAST: dict = {}
_PS_EXE = os.path.join(os.environ.get("SystemRoot", r"C:\Windows"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
DETACHED_PROCESS, CREATE_NEW_PROCESS_GROUP = 0x00000008, 0x00000200

_PS_GATEWAY = r"""
Start-Sleep -Seconds 2
$hermes = Join-Path $env:LOCALAPPDATA 'hermes\bin\hermes.exe'
& $hermes gateway stop --all -y 2>$null | Out-Null
Start-Sleep -Milliseconds 800
Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" | Where-Object { $_.CommandLine -like '*gateway run*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Milliseconds 500
Start-Process $hermes -ArgumentList 'gateway', 'ensure' -WindowStyle Hidden | Out-Null
"""

_PS_RELAY = r"""
Start-Sleep -Seconds 2
$deadline = (Get-Date).AddSeconds(40)
while ((Get-NetTCPConnection -LocalPort __PORT__ -State Listen -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 300 }
Start-Sleep -Milliseconds 500
if (Get-NetTCPConnection -LocalPort __PORT__ -State Listen -ErrorAction SilentlyContinue) { exit 0 }
$launch = Join-Path $env:LOCALAPPDATA 'hermes\launchers'
$pyw = Join-Path $env:LOCALAPPDATA 'hermes\hermes-agent\venv\Scripts\pythonw.exe'
Start-Process $pyw -ArgumentList '-I', ('"' + (Join-Path $launch 'hermes-phone-relay.py') + '"') -WorkingDirectory $launch -WindowStyle Hidden | Out-Null
"""

_PS_TRAY = r"""
Start-Sleep -Seconds 2
Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -like '*hermes-tray.ps1*' -and $_.ProcessId -ne $PID } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe' OR Name='hermes.exe'" | Where-Object { ($_.CommandLine -like '*hermes-phone-relay.py*' -or $_.CommandLine -like '*gateway tickets*') -and $_.ProcessId -ne $PID } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe'" | Where-Object { $_.CommandLine -like '*hermes-vdisplay.py*_daemon*' -and $_.ProcessId -ne $PID } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
$deadline = (Get-Date).AddSeconds(30)
while ((Get-NetTCPConnection -LocalPort __PORT__ -State Listen -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 300 }
Start-Sleep -Seconds 1
if (Get-ScheduledTask -TaskName HermesAndroidTray -ErrorAction SilentlyContinue) { Start-ScheduledTask -TaskName HermesAndroidTray } else { Start-Process wscript.exe -ArgumentList '//B', '//Nologo', ('"' + (Join-Path $env:LOCALAPPDATA 'hermes\launchers\hermes-tray.vbs') + '"') -WindowStyle Hidden | Out-Null }
"""

_RESTART_SCRIPTS = {"gateway": _PS_GATEWAY,
                    "relay": _PS_RELAY.replace("__PORT__", str(PORT)),
                    "tray": _PS_TRAY.replace("__PORT__", str(PORT))}


def _restart_spawn(script: str) -> list:
    """Starts [script] as a detached, windowless PowerShell (argument list). Returns the argv; dry run starts nothing."""
    import base64
    dbg = os.path.join(os.environ.get("LOCALAPPDATA", ""), "hermes", "launchers", "restart-helper.log")
    script = "try { Start-Transcript -Path '" + dbg + "' -Force | Out-Null } catch {}; " + script
    argv = [_PS_EXE, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden",
            "-EncodedCommand", base64.b64encode(script.encode("utf-16-le")).decode("ascii")]
    if not RESTART_DRY_RUN:
        subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         close_fds=True, creationflags=CREATE_NEW_PROCESS_GROUP | NO_WINDOW)
    return argv


def _relay_exit():
    """Ends this relay process (1 s after its answer went out; the restart helper relaunches it)."""
    logging.shutdown()
    sys.stdout.flush()
    sys.stderr.flush()
    os._exit(0)


async def pc_restart(req: web.Request):
    """POST /pc/restart/{what}, what = gateway | relay | tray: Bearer required, no body. Answers first, then acts."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    what = req.match_info.get("what", "")
    if what not in _RESTART_SCRIPTS:
        return web.json_response({"ok": False, "error": "unknown target"}, status=404)
    now = time.monotonic()
    if now - _RESTART_LAST.get(what, -1e9) < RESTART_COOLDOWN:
        return web.json_response({"ok": False, "error": "already restarting"}, status=409)
    _RESTART_LAST[what] = now
    try:
        _restart_spawn(_RESTART_SCRIPTS[what])
    except OSError as e:
        log.warning("restart %s: helper not started: %s", what, e)
        return web.json_response({"ok": False, "error": "helper not started"}, status=500)
    log.info("phone restart requested: %s", what)
    if what == "relay" and not RESTART_DRY_RUN:
        asyncio.get_running_loop().call_later(1.0, _relay_exit)
    return web.json_response({"ok": True, "restart": what})


# ---- PC power from the phone: POST /pc/power/{reboot|shutdown|abort} (Bearer, no body) ------------------------------
# reboot / shutdown answer {"ok": true, "in_s": 15}; the PC then goes down 15 s later via a detached shutdown.exe call
# with /t 15. abort runs shutdown.exe with /a to cancel a pending reboot or shutdown. Both share the restart cooldown.
POWER_DELAY_S = 15
_POWER_FLAGS = {"reboot": "/r", "shutdown": "/s"}
_SHUTDOWN_EXE = os.path.join(os.environ.get("SystemRoot", r"C:\Windows"), "System32", "shutdown.exe")


def _power_spawn(argv: list) -> None:
    """Starts [argv] (shutdown.exe) detached and windowless. Dry run (RESTART_DRY_RUN) starts nothing."""
    if not RESTART_DRY_RUN:
        subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         close_fds=True, creationflags=CREATE_NEW_PROCESS_GROUP | NO_WINDOW)


async def pc_power(req: web.Request):
    """POST /pc/power/{what}, what = reboot | shutdown | abort: Bearer required, no body. Answers first, then acts."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    what = req.match_info.get("what", "")
    if what == "abort":
        if RESTART_DRY_RUN:
            return web.json_response({"ok": True, "dry_run": True})
        try:
            done = await asyncio.to_thread(subprocess.run, [_SHUTDOWN_EXE, "/a"], stdin=subprocess.DEVNULL,
                                           capture_output=True, timeout=10, creationflags=NO_WINDOW)
        except (OSError, subprocess.SubprocessError) as e:
            log.warning("power abort: cancel not run: %s", e)
            return web.json_response({"ok": False, "error": "abort not run"}, status=500)
        log.info("phone power abort -> rc %s", done.returncode)
        if done.returncode != 0:
            return web.json_response({"ok": False, "error": "nothing to cancel", "rc": done.returncode}, status=409)
        return web.json_response({"ok": True})
    if what not in _POWER_FLAGS:
        return web.json_response({"ok": False, "error": "unknown target"}, status=404)
    key = "power:" + what
    now = time.monotonic()
    if now - _RESTART_LAST.get(key, -1e9) < RESTART_COOLDOWN:
        return web.json_response({"ok": False, "error": "already requested"}, status=409)
    _RESTART_LAST[key] = now
    try:
        _power_spawn([_SHUTDOWN_EXE, _POWER_FLAGS[what], "/t", str(POWER_DELAY_S)])
    except OSError as e:
        log.warning("power %s: not started: %s", what, e)
        return web.json_response({"ok": False, "error": "power command not started"}, status=500)
    log.info("phone power requested: %s in %s s", what, POWER_DELAY_S)
    return web.json_response({"ok": True, "in_s": POWER_DELAY_S})


async def _watchdog(app):
    """After hibernate/resume the Tailscale socket can go dead while the process lives on.
    Probe our own /health every 60 s; after 3 straight failures exit, so the scheduled
    task (Hermes_PhoneRelay, every 5 min / on wake / at logon) starts a fresh instance."""
    async def loop():
        fails = 0
        await asyncio.sleep(60)
        while True:
            try:
                async with ClientSession() as s:
                    async with s.get(f"http://127.0.0.1:{PORT}/health", timeout=__import__("aiohttp").ClientTimeout(total=10)) as r:
                        fails = 0 if r.status == 200 else fails + 1
            except Exception:
                fails += 1
            if fails >= 3:
                log.warning("self health check failed 3x; exiting for restart")
                os._exit(3)
            await asyncio.sleep(60)
    app["watchdog"] = asyncio.create_task(loop())


# ---- dashboard passthrough (GET /dash/<allow-listed path>) ----------------------------------------------------------
# The Hermes dashboard (REST: skills, memory, toolsets, plugins, usage) binds 127.0.0.1 only. On loopback it has no login page but
# every /api call needs the X-Hermes-Session-Token header. The relay owns a dedicated instance (DASH_PORT) started with a fixed token
# kept in launchers/dashboard.token; the phone never sees that token, it only presents its device token.
DASH_PORT = int(os.environ.get("RELAY_DASH_PORT", "9120"))
DASH_TOKEN_FILE = HERMES_HOME / "launchers" / "dashboard.token"
DASH_READ_ONLY = {"status", "skills", "memory", "tools/toolsets", "dashboard/plugins", "analytics/usage",
                    "cron/jobs", "env", "mcp/servers", "logs"}
_DASH_LOCK = None


def _dash_token() -> str:
    try:
        t = DASH_TOKEN_FILE.read_text(encoding="utf-8").strip()
        if len(t) >= 32:
            return t
    except OSError:
        pass
    import secrets
    t = secrets.token_urlsafe(32)
    DASH_TOKEN_FILE.parent.mkdir(parents=True, exist_ok=True)
    DASH_TOKEN_FILE.write_text(t, encoding="utf-8")
    return t


async def _dash_up(tok: str) -> bool:
    try:
        async with _http().get(f"http://127.0.0.1:{DASH_PORT}/api/skills", headers={"X-Hermes-Session-Token": tok},
                               timeout=__import__("aiohttp").ClientTimeout(total=5)) as r:
            return r.status == 200
    except Exception:
        return False


async def _dash_ensure(tok: str) -> bool:
    """True once our dashboard answers with our token; starts it on first use (orphans from an earlier relay are reused)."""
    global _DASH_LOCK
    if _DASH_LOCK is None:
        _DASH_LOCK = asyncio.Lock()
    async with _DASH_LOCK:
        if await _dash_up(tok):
            return True
        env = dict(os.environ, HERMES_DASHBOARD_SESSION_TOKEN=tok)
        await asyncio.create_subprocess_exec(
            HERMES, "dashboard", "--host", "127.0.0.1", "--port", str(DASH_PORT), "--no-open", "--skip-build",
            env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, creationflags=NO_WINDOW)
        for _ in range(45):
            await asyncio.sleep(1)
            if await _dash_up(tok):
                return True
        return False


# Response filters for the read-only paths that carry secret-adjacent data. Each is an ALLOW-list of keys, so env values,
# MCP env/args/url/command and cron prompts never reach the phone even if the dashboard adds fields later.
_DASH_LOG_FILES = {"agent", "errors", "gateway"}
_DASH_LOG_MAX_LINES = 200
_DASH_LOG_MAX_LINE = 1000
_DASH_LOG_MAX_BYTES = 64 * 1024
_DASH_SECRET_RE = re.compile(r"(sk-[A-Za-z0-9_\-]{8,}|gh[pousr]_[A-Za-z0-9]{12,}|Bearer\s+\S+|"
                             r"(?i:(api[_-]?key|token|secret|password|authorization)\w*)\s*[=:]\s*(?:Bearer\s+)?\S+)")


def _dash_filter_env(data):
    """Dashboard /api/env is {NAME: {is_set, redacted_value, ...}}. Keep NAME + is_set + labels; never values or previews."""
    if not isinstance(data, dict):
        raise ValueError("env: unexpected shape")
    keys = ("category", "description", "provider", "provider_label", "channel_managed", "custom", "advanced")
    out = []
    for name, row in sorted(data.items()):
        if not isinstance(row, dict):
            continue
        item = {"name": str(name), "is_set": bool(row.get("is_set"))}
        for k in keys:
            v = row.get(k)
            if isinstance(v, str):
                item[k] = v[:300]
            elif isinstance(v, bool) or v is None:
                item[k] = v
        out.append(item)
    return {"vars": out}


def _dash_filter_cron(data):
    """Dashboard /api/cron/jobs (list or {"jobs": [...]}). Keep scheduling/status fields; drop prompts, scripts, targets."""
    jobs = data.get("jobs", []) if isinstance(data, dict) else data
    if not isinstance(jobs, list):
        raise ValueError("cron: unexpected shape")
    keys = ("id", "name", "profile", "schedule_display", "enabled", "state", "next_run_at", "last_run_at", "last_status")
    out = []
    for job in jobs:
        if isinstance(job, dict):
            row = {}
            for k in keys:
                v = job.get(k)
                if isinstance(v, str):
                    row[k] = v[:300]
                elif isinstance(v, (int, float, bool)) or v is None:
                    row[k] = v
            out.append(row)
    return {"jobs": out}


def _dash_filter_mcp(data):
    """Dashboard /api/mcp/servers. Keep name/transport/enabled/source/tool names; drop url, command, args, env, headers."""
    servers = data.get("servers", []) if isinstance(data, dict) else data
    if not isinstance(servers, list):
        raise ValueError("mcp: unexpected shape")
    out = []
    for s in servers:
        if not isinstance(s, dict):
            continue
        tools = s.get("tools")
        out.append({
            "name": str(s.get("name") or "")[:200],
            "transport": str(s.get("transport") or "unknown")[:32],
            "enabled": bool(s.get("enabled")),
            "auth": s.get("auth") if isinstance(s.get("auth"), str) else None,
            "source": str(s.get("source") or "")[:32],
            "plugin": s.get("plugin") if isinstance(s.get("plugin"), str) else None,
            "tools": [str(t)[:120] for t in tools][:200] if isinstance(tools, list) else None,
        })
    return {"servers": out}


def _dash_filter_logs(data):
    """Dashboard /api/logs. Redact key-shaped substrings, cap line length, line count and total bytes."""
    lines = data.get("lines", []) if isinstance(data, dict) else []
    if not isinstance(lines, list):
        raise ValueError("logs: unexpected shape")
    kept = [_DASH_SECRET_RE.sub("[redacted]", str(line))[:_DASH_LOG_MAX_LINE] for line in lines[-_DASH_LOG_MAX_LINES:]]
    total = sum(len(s) for s in kept)
    dropped = 0
    while kept and total > _DASH_LOG_MAX_BYTES:
        total -= len(kept.pop(0))
        dropped += 1
    return {"file": str(data.get("file", "agent"))[:32] if isinstance(data, dict) else "agent",
            "lines": kept, "truncated": dropped > 0 or len(lines) > len(kept)}


_DASH_FILTERS = {"env": _dash_filter_env, "cron/jobs": _dash_filter_cron, "mcp/servers": _dash_filter_mcp, "logs": _dash_filter_logs}


async def dash_proxy(req: web.Request):
    """GET /dash/<path> -> dashboard /api/<path> for the read-only allow-list (Bearer required)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    tail = req.match_info["tail"].strip("/")
    if req.method != "GET" or tail not in DASH_READ_ONLY:
        return web.json_response({"error": "not allowed"}, status=403)
    profile = req.query.get("profile")
    if profile is not None and not profile_ok(profile):
        return web.json_response({"error": "unknown profile"}, status=400)
    filt = _DASH_FILTERS.get(tail)
    params = {}
    if profile is not None:
        params["profile"] = profile
    if tail == "logs":
        # Only the keys the log view uses are forwarded; line count is clamped, file is allow-listed.
        if req.query.get("file", "agent") not in _DASH_LOG_FILES:
            return web.json_response({"error": "unknown log file"}, status=400)
        try:
            n = int(req.query.get("lines", "100"))
        except ValueError:
            return web.json_response({"error": "bad lines"}, status=400)
        params = {"file": req.query.get("file", "agent"), "lines": str(max(1, min(n, _DASH_LOG_MAX_LINES)))}
        if req.query.get("level"):
            params["level"] = req.query["level"][:16]
        if req.query.get("search"):
            params["search"] = req.query["search"][:200]
        if profile is not None:
            params["profile"] = profile
    tok = _dash_token()
    if not await _dash_ensure(tok):
        return web.json_response({"error": "dashboard unavailable"}, status=503)
    try:
        qs = ("?" + "&".join(f"{k}={quote(v, safe='')}" for k, v in params.items())) if params else ""
        async with _http().get(f"http://127.0.0.1:{DASH_PORT}/api/{tail}{qs}", headers={"X-Hermes-Session-Token": tok},
                               timeout=__import__("aiohttp").ClientTimeout(total=30)) as r:
            data = await r.read()
            status = r.status
            ctype = r.content_type or "application/json"
        if filt is None:
            return web.Response(status=status, body=data, content_type=ctype)
        if status != 200:
            return web.json_response({"error": f"dashboard status {status}"}, status=status if status in (404, 503) else 502)
        try:
            filtered = filt(json.loads(data.decode("utf-8") or "null"))
        except Exception as e:
            log.warning("dash %s filter failed: %s", tail, e)
            return web.json_response({"error": "unexpected dashboard response"}, status=502)
        return web.json_response(filtered)
    except Exception as e:
        log.warning("dash %s failed: %s", tail, e)
        return web.json_response({"error": f"dashboard unavailable: {e}"}, status=502)


# ---- dashboard writes (PUT /dash/...): only the skill and toolset enable switches ----------------------------------
# PUT /dash/skills/toggle {"name", "enabled"} and PUT /dash/tools/toolsets/<name> {"enabled"} are the ONLY writable routes.
# The profile travels as ?profile=, the body is size-limited and must carry exactly the expected keys.
_DASH_WRITE_MAX = 1024
_DASH_NAME_RE = r"[A-Za-z0-9_][A-Za-z0-9_.\-]{0,127}"
_DASH_TOOLSET_PATH = re.compile(r"tools/toolsets/(" + _DASH_NAME_RE + r")")


async def dash_write(req: web.Request):
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    tail = req.match_info["tail"].strip("/")
    if req.method != "PUT":
        return web.json_response({"error": "not allowed"}, status=403)
    if tail == "skills/toggle":
        keys = {"name", "enabled"}
    elif _DASH_TOOLSET_PATH.fullmatch(tail):
        keys = {"enabled"}
    else:
        return web.json_response({"error": "not allowed"}, status=403)
    profile = req.query.get("profile")
    if profile is not None and not profile_ok(profile):
        return web.json_response({"error": "unknown profile"}, status=400)
    if req.content_length is None or req.content_length > _DASH_WRITE_MAX:
        return web.json_response({"error": "body too large"}, status=413)
    try:
        body = json.loads((await req.read()).decode("utf-8") or "null")
    except Exception:
        body = None
    if not isinstance(body, dict) or set(body) != keys or not isinstance(body.get("enabled"), bool):
        return web.json_response({"error": "bad request"}, status=400)
    if tail == "skills/toggle":
        if not isinstance(body["name"], str) or re.fullmatch(_DASH_NAME_RE, body["name"]) is None:
            return web.json_response({"error": "bad request"}, status=400)
        payload = {"name": body["name"], "enabled": body["enabled"]}
    else:
        payload = {"enabled": body["enabled"]}
    tok = _dash_token()
    if not await _dash_ensure(tok):
        return web.json_response({"error": "dashboard unavailable"}, status=503)
    qs = ("?profile=" + quote(profile, safe="")) if profile is not None else ""
    try:
        async with _http().put(f"http://127.0.0.1:{DASH_PORT}/api/{tail}{qs}", json=payload,
                               headers={"X-Hermes-Session-Token": tok},
                               timeout=__import__("aiohttp").ClientTimeout(total=30)) as r:
            data = await r.read()
            status = r.status
            ctype = r.content_type or "application/json"
    except Exception as e:
        log.warning("dash write %s failed: %s", tail, e)
        return web.json_response({"error": f"dashboard unavailable: {e}"}, status=502)
    log.info("dash write %s -> %s", tail, status)
    return web.Response(status=status, body=data, content_type=ctype)


# ---- background-task progress (POST /bgtasks) ----------------------------------------------------------------------
# The gateway already lists a session's background processes (WS RPC `process.list`: id, command, cwd, status, exit_code,
# uptime_seconds, output_tail). The phone calls that on its own socket and posts the rows here; the relay only adds what
# needs the PC: parsing progress from the output tail and, for silent downloads (`curl -s -o f URL`), file size vs Content-Length.
_ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
_CURL_HDR = re.compile(r"%\s+Total\s+%\s+Received")
_CURL_ROW = re.compile(r"^\s*(\d{1,3})\s+\S+\s+\d{1,3}\s+\S+\s+\d{1,3}\s+\S+")   # " 45 4672M  45 2100M  0 0 ..."
_PCT = re.compile(r"(?<![\w.])(\d{1,3}(?:\.\d+)?)\s?%")
_COUNT = re.compile(r"(?<![\w/.:\-])(\d{1,9})/(\d{1,9})(?![\w/.:\-])")
_SIZE_TTL = 60.0
_TOTALS = {}          # url -> (monotonic ts, content-length|None)


def _lines(tail: str) -> list:
    return [l for l in re.split(r"[\r\n]+", _ANSI.sub("", tail or "")) if l.strip()]


def parse_progress(tail: str):
    """(percent 0-100 | None, detail | None) from a process output tail. Last meaningful signal wins."""
    ls = _lines(tail)
    for i in range(len(ls) - 1, -1, -1):
        l = ls[i]
        m = _CURL_ROW.match(l)
        if m and any(_CURL_HDR.search(h) for h in ls[max(0, i - 3):i]) and int(m.group(1)) <= 100:   # curl meter: first column = %
            return float(m.group(1)), l.strip()[:120]
        pcts = [float(x) for x in _PCT.findall(l) if float(x) <= 100]
        if pcts:                                                       # tqdm / wget / pip / curl -# / generic
            return pcts[-1], l.strip()[:120]
        c = _COUNT.findall(l)
        if c:
            a, b = int(c[-1][0]), int(c[-1][1])
            if b >= 2 and a <= b:
                return round(100.0 * a / b, 1), f"{a}/{b}"
    return None, None


def _out_file_url(command: str, cwd):
    """(output path, url) for curl -o/--output FILE or wget -O/-P style commands, else (None, None)."""
    import shlex
    try:
        t = shlex.split(command or "", posix=True)
    except ValueError:
        return None, None
    url = next((x for x in t if re.match(r"https?://", x)), None)
    out = None
    for i, x in enumerate(t[:-1]):
        base = os.path.basename(t[0]).lower()
        if x == "--output" or x == "-O" and "wget" in base or re.fullmatch(r"-[A-Za-z]*o", x) and "curl" in base \
                or x == "--output-document":
            out = t[i + 1]
        elif x.startswith("--output="):
            out = x.split("=", 1)[1]
    if not url or not out:
        return None, None
    path = Path(out)
    if not path.is_absolute() and cwd:
        path = Path(cwd) / path
    return path, url


def _content_length(url: str):
    now = time.monotonic()
    hit = _TOTALS.get(url)
    if hit and (hit[1] is not None or now - hit[0] < _SIZE_TTL):
        return hit[1]
    import urllib.request
    n = None
    try:
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=6) as r:   # follows redirects
            n = int(r.headers.get("Content-Length") or 0) or None
    except Exception:
        n = None
    _TOTALS[url] = (now, n)
    if len(_TOTALS) > 64:
        _TOTALS.pop(next(iter(_TOTALS)), None)
    return n


def _fmt_bytes(n: float) -> str:
    for u in ("B", "KB", "MB", "GB"):
        if n < 1024 or u == "GB":
            return f"{n:.0f} {u}" if u == "B" else f"{n:.1f} {u}"
        n /= 1024


def bgtask_progress(row: dict) -> dict:
    """Enrich one process.list row (blocking: stat + maybe one HEAD)."""
    tail = str(row.get("output_tail") or row.get("output_preview") or "")
    ls = _lines(tail)
    pct, detail = parse_progress(tail)
    if pct is None and row.get("status") == "running":
        path, url = _out_file_url(str(row.get("command") or ""), row.get("cwd"))
        try:
            size = path.stat().st_size if path else None
        except OSError:
            size = None
        if size:
            total = _content_length(url)
            if total and size <= total:
                pct, detail = round(100.0 * size / total, 1), f"{_fmt_bytes(size)} / {_fmt_bytes(total)}"
            else:
                detail = _fmt_bytes(size)
    if row.get("status") != "running" and row.get("exit_code") == 0 and pct is not None:
        pct = 100.0
    return {"id": row.get("session_id"), "percent": pct, "detail": detail, "last": ls[-1].strip()[:200] if ls else "",
            "tail": ls[-30:]}


async def bgtasks(req: web.Request):
    """POST /bgtasks {processes:[process.list rows]} -> {tasks:[{id, percent|null, detail|null, last, tail:[<=30 lines]}]}. Read-only."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    try:
        rows = [r for r in (await req.json()).get("processes", [])[:20] if isinstance(r, dict)]
    except Exception as e:
        return web.json_response({"error": str(e)}, status=400)
    return web.json_response({"tasks": [await _io(bgtask_progress, r) for r in rows]})


async def health(_req):
    return web.json_response({"status": "ok", "relay": "hermes-phone-relay", "host": socket.gethostname()})


async def ws_handler(req: web.Request):
    dev = _auth_id(req)
    if dev is None:
        return web.json_response({"error": "unauthorized"}, status=401)
    profile = req.query.get("profile", "default")
    if not profile_ok(profile):
        return web.json_response({"error": "unknown profile"}, status=404)
    global _WS_COUNT, _LAST_PHONE_AT
    if _WS_COUNT >= MAX_WS:
        return web.json_response({"error": "too many connections"}, status=503, headers={"Retry-After": "5"})
    _WS_COUNT += 1
    try:
        try:
            a = await attach(profile)
        except Exception as e:
            log.warning("attach failed for %s: %s", profile, e)
            return web.json_response({"error": f"gateway unavailable: {e}"}, status=503, headers={"Retry-After": "3"})

        phone = web.WebSocketResponse(heartbeat=25, max_msg_size=0)
        await phone.prepare(req)
        _dev_track(dev, phone, True)
        log.info("phone connected profile=%s from %s (open=%d)", profile, req.remote, _WS_COUNT)
        try:
            async with ClientSession() as s:
                try:
                    up = await s.ws_connect(a["url"], protocols=a["protocols"], max_msg_size=0, heartbeat=25)
                except Exception as e:
                    log.warning("upstream connect failed: %s", e)
                    await phone.close(code=1011, message=b"upstream connect failed")
                    return phone

                inject = a.get("inject")

                async def pump(src, dst, name):
                    try:
                        async for m in src:
                            if m.type == WSMsgType.TEXT:
                                data = inject_profile(m.data, inject) if inject and src is phone else m.data
                                await asyncio.wait_for(dst.send_str(data), SEND_TIMEOUT)
                            elif m.type == WSMsgType.BINARY:
                                await asyncio.wait_for(dst.send_bytes(m.data), SEND_TIMEOUT)
                            elif m.type in (WSMsgType.ERROR, WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.CLOSED):
                                break
                    except asyncio.CancelledError:
                        raise
                    except Exception as e:  # one dead peer must never take the process or other sockets down
                        log.info("%s pump ended: %r", name, e)
                    log.info("%s closed", name)

                tasks = [asyncio.create_task(pump(phone, up, "phone")), asyncio.create_task(pump(up, phone, "gateway"))]
                try:
                    await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                finally:
                    for t in tasks:
                        t.cancel()
                    await asyncio.gather(*tasks, return_exceptions=True)
                    await asyncio.shield(up.close())
        finally:
            _dev_track(dev, phone, False)
            await phone.close()
            log.info("phone disconnected profile=%s", profile)
        return phone
    finally:
        _LAST_PHONE_AT = time.time()
        _WS_COUNT -= 1


# ---- connected clients (for the tray): who talked to the relay recently, and over which path ----
_CLIENTS = {}   # (ip, ua) -> {"first": ts, "last": ts, "n": count}


def _conn_kind(ip: str) -> str:
    import ipaddress
    try:
        a = ipaddress.ip_address(ip.split("%")[0])
    except ValueError:
        return "unknown"
    if a.is_loopback:
        return "local"
    if a.version == 4:
        if a in ipaddress.ip_network("100.64.0.0/10"):
            return "tailscale"
        if a in ipaddress.ip_network("192.168.137.0/24"):
            return "hotspot"
        if a.is_private:
            return "lan"
    elif a in ipaddress.ip_network("fd7a:115c:a1e0::/48"):
        return "tailscale"
    return "other"


@web.middleware
async def _track_clients(req, handler):
    try:
        p = req.path
        if p != "/health" and p != "/_clients":
            ip = req.remote or "?"
            ua = (req.headers.get("User-Agent") or "")[:60]
            if _conn_kind(ip) != "local":
                k = (ip, ua)
                now = time.time()
                e = _CLIENTS.get(k)
                if e is None:
                    if len(_CLIENTS) > 200:
                        _CLIENTS.clear()
                    e = _CLIENTS[k] = {"first": now, "last": now, "n": 0}
                e["last"] = now
                e["n"] += 1
    except Exception:
        pass
    return await handler(req)


async def clients_get(req):
    """GET /_clients (loopback only): clients seen in the last 3 minutes."""
    if _conn_kind(req.remote or "") != "local":
        return web.json_response({"error": "forbidden"}, status=403)
    now = time.time()
    out = []
    for (ip, ua), e in list(_CLIENTS.items()):
        age = now - e["last"]
        if age <= 180:
            out.append({"ip": ip, "via": _conn_kind(ip), "ua": ua, "age": int(age), "n": e["n"]})
    out.sort(key=lambda x: x["age"])
    return web.json_response({"clients": out})


# ---------------------------------------------------------------- push notifications (ntfy, open source)
# The relay keeps one gateway socket (like a phone would) and, while no phone is connected, publishes a short
# generic message to an ntfy topic (ntfy.sh or self-hosted). The phone's KeepAlive subscriber shows it even when
# the app process is dead. Bodies are generic on purpose: no chat or command text goes to the ntfy server.
PUSH_FILE = HERMES_HOME / "launchers" / "push.json"
PUSH_EVENTS = ("reply", "approval", "cron", "subagent")
PUSH_DEFAULT = {"ntfy_url": "https://ntfy.sh", "ntfy_topic": "", "events": {k: True for k in PUSH_EVENTS}}
PUSH_PHONE_QUIET = 30      # seconds after the last phone socket closed before pushes may start
PUSH_TOPIC_RE = re.compile(r"[-_A-Za-z0-9]{1,64}")
_PUSH_LOCK = threading.Lock()
_PUSH_SEEN = {}            # dedupe key -> time first seen
_PUSH_TASK = None
_LAST_PHONE_AT = 0.0       # time the last phone socket closed (0 = never)


def _push_load() -> dict:
    cfg = json.loads(json.dumps(PUSH_DEFAULT))
    try:
        d = json.loads(PUSH_FILE.read_text(encoding="utf-8"))
        if isinstance(d, dict):
            cfg["ntfy_url"] = str(d.get("ntfy_url") or cfg["ntfy_url"])
            cfg["ntfy_topic"] = str(d.get("ntfy_topic") or "")
            ev = d.get("events") if isinstance(d.get("events"), dict) else {}
            for k in PUSH_EVENTS:
                cfg["events"][k] = bool(ev.get(k, True))
    except (OSError, ValueError):
        pass
    return cfg


def _push_save(cfg: dict):
    with _PUSH_LOCK:
        PUSH_FILE.parent.mkdir(parents=True, exist_ok=True)
        tmp = PUSH_FILE.with_name(PUSH_FILE.name + ".tmp")
        tmp.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        os.replace(tmp, PUSH_FILE)


def _push_valid_url(u: str) -> bool:
    from urllib.parse import urlparse
    p = urlparse(u)
    return p.scheme in ("http", "https") and bool(p.netloc) and not p.query and not p.fragment


def _push_state(cfg: dict) -> dict:
    return {"ntfy_url": cfg["ntfy_url"], "ntfy_topic": cfg["ntfy_topic"], "events": dict(cfg["events"])}


def _push_title_header(title: str) -> str:
    """ntfy Title header: ASCII as-is, anything else as an RFC 2047 base64 encoded-word (ntfy decodes it)."""
    if title.isascii():
        return title[:200]
    import base64
    return "=?UTF-8?B?" + base64.b64encode(title.encode("utf-8")).decode("ascii") + "?="


def _push_send(cfg: dict, title: str, body: str, priority: str = "default", kind: str = "") -> int:
    """POST one message to the ntfy topic; returns the HTTP status or raises. Never logs the URL or topic.
    Tags carry the event kind (hermes,reply / hermes,approval / hermes,cron / hermes,subagent) so the phone can route it."""
    import urllib.request
    tags = "hermes" + ("," + kind if kind in PUSH_EVENTS else "")
    if not PUSH_TOPIC_RE.fullmatch(cfg.get("ntfy_topic") or ""):
        raise ValueError("ntfy topic missing or invalid")
    if not _push_valid_url(cfg.get("ntfy_url") or ""):
        raise ValueError("ntfy url invalid")
    url = cfg["ntfy_url"].rstrip("/") + "/" + cfg["ntfy_topic"]
    req = urllib.request.Request(url, data=body.encode("utf-8")[:2000], method="POST", headers={
        "Title": _push_title_header(title), "Priority": priority, "Tags": tags})
    with urllib.request.urlopen(req, timeout=15) as r:
        return r.status


def _push_event(typ: str, sid: str, p: dict):
    """Gateway event -> (kind, title, body, ntfy priority, dedupe key), or None when it is not a push event."""
    key = typ + "|" + sid + "|" + __import__("hashlib").sha1(json.dumps(p, sort_keys=True, default=str).encode()).hexdigest()
    if typ == "message.complete" and str(p.get("outcome") or "") in ("", "completed"):
        return "reply", "Reply finished", "Open Hermes to read it.", "default", key
    if typ in ("approval.request", "clarify.request"):
        return "approval", "Hermes needs your answer", "Open Hermes to respond.", "high", key
    if typ == "subagent.complete":
        failed = str(p.get("status") or p.get("outcome") or "").lower() in ("failed", "error", "errored")
        return "subagent", ("Sub-agent failed" if failed else "Sub-agent finished"), "Open Hermes for details.", ("high" if failed else "default"), key
    if typ == "background.complete":   # UNVERIFIED mapping: treated as a scheduled/background job finishing
        return "cron", "Background job finished", "Open Hermes for details.", "default", key
    return None


async def _push_handle(raw: str):
    try:
        f = json.loads(raw)
    except ValueError:
        return
    if not isinstance(f, dict) or f.get("method") != "event":
        return
    prm = f.get("params") if isinstance(f.get("params"), dict) else {}
    ev = _push_event(str(prm.get("type") or ""), str(prm.get("session_id") or ""),
                     prm.get("payload") if isinstance(prm.get("payload"), dict) else {})
    if ev is None:
        return
    kind, title, body, prio, key = ev
    cfg = _push_load()
    if not cfg["ntfy_topic"] or not cfg["events"].get(kind, True):
        return
    if _WS_COUNT > 0 or time.time() - _LAST_PHONE_AT < PUSH_PHONE_QUIET:   # a phone is connected or only just left
        return
    now = time.time()
    for k in [k for k, t in _PUSH_SEEN.items() if now - t > 3600]:
        del _PUSH_SEEN[k]
    if key in _PUSH_SEEN:
        return
    _PUSH_SEEN[key] = now
    try:
        st = await asyncio.get_running_loop().run_in_executor(None, _push_send, cfg, title, body, prio, kind)
        log.info("push sent kind=%s status=%s", kind, st)
    except Exception as e:
        log.info("push failed kind=%s: %s", kind, type(e).__name__)


async def _push_watch():
    """One long-lived gateway socket for the default profile; reconnects with backoff. Never dies on errors."""
    from aiohttp import ClientSession, WSMsgType
    backoff = 5
    while True:
        try:
            a = await _attach_slow("default")  # passive listener: keep the profile-bound socket (no requests to stamp)
            async with ClientSession() as s:
                async with s.ws_connect(a["url"], protocols=a["protocols"], max_msg_size=0, heartbeat=25) as up:
                    backoff = 5
                    log.info("push watcher attached")
                    async for m in up:
                        if m.type == WSMsgType.TEXT:
                            await _push_handle(m.data)
                        elif m.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.ERROR):
                            break
        except asyncio.CancelledError:
            raise
        except Exception as e:
            log.info("push watcher: %s", type(e).__name__)
        await asyncio.sleep(backoff)
        backoff = min(backoff * 2, 60)


async def _push_start(_app=None):
    global _PUSH_TASK
    _PUSH_TASK = asyncio.get_running_loop().create_task(_push_watch())


async def push_config(req: web.Request):
    """GET /config/push -> settings; POST {ntfy_url?, ntfy_topic?, events?: {kind: bool}} -> saved settings."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    if req.method == "POST":
        try:
            body = await req.json()
        except ValueError:
            return web.json_response({"error": "bad request"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"error": "bad request"}, status=400)
        cfg = await asyncio.get_running_loop().run_in_executor(_IO_POOL, _push_load)
        if "ntfy_url" in body:
            u = str(body["ntfy_url"] or "").strip().rstrip("/")
            if not _push_valid_url(u):
                return web.json_response({"error": "bad ntfy_url"}, status=400)
            cfg["ntfy_url"] = u
        if "ntfy_topic" in body:
            t = str(body["ntfy_topic"] or "").strip()
            if t and not PUSH_TOPIC_RE.fullmatch(t):
                return web.json_response({"error": "bad ntfy_topic (letters, digits, - and _, max 64)"}, status=400)
            cfg["ntfy_topic"] = t
        ev = body.get("events") if isinstance(body.get("events"), dict) else {}
        for k, v in ev.items():
            if k in PUSH_EVENTS:
                cfg["events"][k] = bool(v)
        try:
            await asyncio.get_running_loop().run_in_executor(_IO_POOL, _push_save, cfg)
        except OSError as e:
            log.warning("push settings write failed: %s", type(e).__name__)
            return web.json_response({"error": "write failed"}, status=500)
    return web.json_response(_push_state(await asyncio.get_running_loop().run_in_executor(_IO_POOL, _push_load)))


async def push_test(req: web.Request):
    """POST /config/push/test -> sends one test message to the configured topic now (ignores quiet rules)."""
    if not _authed(req):
        return web.json_response({"error": "unauthorized"}, status=401)
    cfg = await asyncio.get_running_loop().run_in_executor(_IO_POOL, _push_load)
    try:
        st = await asyncio.get_running_loop().run_in_executor(None, _push_send, cfg, "Hermes test", "Push notifications are working.", "default")
    except Exception as e:
        return web.json_response({"ok": False, "error": str(e) or type(e).__name__}, status=502)
    return web.json_response({"ok": True, "status": st})


# ---- admin: skills & plugins management ----------------------------------------------------------------------------
# Routes: GET /admin/skills/{list,detail,file,search}, POST /admin/skills/{install,uninstall,update},
# GET /admin/plugins/{list,detail,search}, POST /admin/plugins/{install,enable,remove}. Reads use the CLI's --json
# output, the dashboard API, or local files under the profile home. Writes run `hermes` with an argument list
# (never shell=True), stdin closed so a prompt cannot hang, a hard timeout, and capped output. Every identifier is
# checked against an allowlist before it reaches argv; "--" ends option parsing before free-text queries.
_ADM_OUT_MAX = 256 * 1024
_ADM_BODY_MAX = 4096
_ADM_TIMEOUT_READ = 60
_ADM_TIMEOUT_WRITE = 120
_ADM_NAME_RE = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
_ADM_SKILL_ID_RE = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_./:@-]{0,199}")
_ADM_PLUGIN_ID_RE = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}"
                               r"|[A-Za-z0-9_.-]{1,64}/[A-Za-z0-9_.-]{1,100}"
                               r"|https://github\.com/[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}(\.git)?")
_ADM_QUERY_RE = re.compile(r"[^\x00-\x1f\x7f]{1,120}")
_ADM_PATH_MAX = 300
_ADM_SOURCES = {"all", "official", "skills-sh", "well-known", "github", "clawhub", "lobehub", "browse-sh",
                "nvidia", "openai", "anthropic", "huggingface", "voltagent", "gstack", "minimax"}


def _adm_deny(req):
    return None if _authed(req) else web.json_response({"error": "unauthorized"}, status=401)


async def _adm_body(req):
    if req.content_length is None or req.content_length > _ADM_BODY_MAX:
        return None
    try:
        body = json.loads((await req.read()).decode("utf-8") or "null")
    except Exception:
        return None
    return body if isinstance(body, dict) else None


def _adm_profile_home(profile):
    return HERMES_HOME if profile == "default" else HERMES_HOME / "profiles" / profile


def _adm_profiles_all():
    names = ["default"]
    root = HERMES_HOME / "profiles"
    if root.is_dir():
        names += sorted(d.name for d in root.iterdir() if d.is_dir() and profile_ok(d.name))
    return names


def _adm_profile_arg(req):
    p = req.query.get("profile", "default")
    return p if profile_ok(p) else None


async def _adm_cli(profile, args, timeout):
    argv = [HERMES] + ([] if profile == "default" else ["-p", profile]) + [str(a) for a in args]
    try:
        proc = await asyncio.create_subprocess_exec(*argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                                    stderr=subprocess.PIPE, creationflags=NO_WINDOW)
    except OSError as e:
        return {"ok": False, "error": f"cannot start hermes: {e}"}
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        return {"ok": False, "error": f"timed out after {timeout}s"}
    return {"ok": proc.returncode == 0, "code": proc.returncode,
            "output": out[:_ADM_OUT_MAX].decode("utf-8", "replace"),
            "stderr": err[-2000:].decode("utf-8", "replace")}


def _adm_parse_json(res):
    if not res.get("ok"):
        return None, res.get("error") or res.get("stderr") or f"exit {res.get('code')}"
    try:
        return json.loads(res["output"]), None
    except ValueError:
        return None, "unparseable CLI output"


async def _adm_dash(method, tail, profile):
    tok = _dash_token()
    if not await _dash_ensure(tok):
        return 503, {"error": "dashboard unavailable"}
    qs = "?profile=" + quote(profile, safe="")
    try:
        async with _http().request(method, f"http://127.0.0.1:{DASH_PORT}/api/{tail}{qs}",
                                   headers={"X-Hermes-Session-Token": tok},
                                   timeout=__import__("aiohttp").ClientTimeout(total=30)) as r:
            return r.status, json.loads((await r.read()).decode("utf-8") or "null")
    except Exception as e:
        return 502, {"error": f"dashboard unavailable: {e}"}


def _adm_find_skill_dir(profile, name):
    roots = (_adm_profile_home(profile) / "skills", HERMES_HOME / "hermes-agent" / "skills",
             HERMES_HOME / "hermes-agent" / "optional-skills")
    for root in roots:
        if not root.is_dir():
            continue
        for dirpath, _dirs, files in os.walk(root):
            if "SKILL.md" in files and os.path.basename(dirpath) == name:
                return Path(dirpath)
    return None


def _adm_find_plugin_dir(profile, name):
    for root in (_adm_profile_home(profile) / "plugins", HERMES_HOME / "hermes-agent" / "plugins"):
        d = root / name
        if (d / "plugin.yaml").is_file():
            return d
    return None


def _adm_safe_join(base, rel):
    if not rel or len(rel) > _ADM_PATH_MAX or rel.startswith(("/", "\\")) or ":" in rel or "\x00" in rel:
        return None
    try:
        p = (base / rel).resolve()
        p.relative_to(base.resolve())
    except (ValueError, OSError):
        return None
    return p if p.is_file() else None


def _adm_list_files(base, limit=400):
    out = []
    for dirpath, dirs, files in os.walk(base):
        dirs[:] = [d for d in dirs if d not in ("__pycache__", "node_modules", ".git")]  # tests/ kept: files are listed
        for f in files:
            out.append(Path(dirpath, f).relative_to(base).as_posix())
            if len(out) >= limit:
                return sorted(out)
    return sorted(out)


def _adm_read_text(path, cap):
    data = path.read_bytes()[:cap]
    return data.decode("utf-8", "replace")


async def adm_skills_list(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p = _adm_profile_arg(req)
    if p is None:
        return web.json_response({"error": "unknown profile"}, status=400)
    status, data = await _adm_dash("GET", "skills", p)
    return web.json_response(data, status=status)


async def adm_skills_detail(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p, name = _adm_profile_arg(req), req.query.get("name", "")
    if p is None or not _ADM_NAME_RE.fullmatch(name):
        return web.json_response({"error": "bad request"}, status=400)
    sdir = _adm_find_skill_dir(p, name)
    if sdir is None:
        return web.json_response({"error": "skill not found"}, status=404)
    files = _adm_list_files(sdir)
    return web.json_response({"name": name, "markdown": _adm_read_text(sdir / "SKILL.md", 256 * 1024),
                              "files": files, "path": sdir.as_posix()})


async def adm_skills_file(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p, name, rel = _adm_profile_arg(req), req.query.get("name", ""), req.query.get("path", "")
    if p is None or not _ADM_NAME_RE.fullmatch(name):
        return web.json_response({"error": "bad request"}, status=400)
    sdir = _adm_find_skill_dir(p, name)
    f = _adm_safe_join(sdir, rel) if sdir else None
    if f is None:
        return web.json_response({"error": "file not found"}, status=404)
    return web.json_response({"path": rel, "content": _adm_read_text(f, 256 * 1024)})


async def _adm_add_installs(rows, q, lim):
    """`hermes skills search --json` drops the install count the skills.sh index returns, so add it (best effort)
    as `installs` to rows whose identifier is a skills.sh id. Rows without a known count get no field."""
    try:
        async with _http().get("https://skills.sh/api/search", params={"q": q, "limit": str(max(lim, 50))},
                               timeout=ClientTimeout(total=8)) as r:
            if r.status != 200:
                return
            js = await r.json(content_type=None)
        counts = {x["id"]: x["installs"] for x in js.get("skills", [])
                  if isinstance(x, dict) and isinstance(x.get("id"), str) and isinstance(x.get("installs"), int)}
    except Exception:
        return
    for row in rows:
        ident = row.get("identifier") if isinstance(row, dict) else None
        if not isinstance(ident, str):
            continue
        for sid, n in counts.items():
            if ident == sid or ident.endswith("/" + sid):
                row["installs"] = n
                break


async def adm_skills_search(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p, q = _adm_profile_arg(req), req.query.get("q", "")
    src = req.query.get("source", "all")
    try:
        lim = min(50, max(1, int(req.query.get("limit", "20"))))
    except ValueError:
        lim = 20
    if p is None or not _ADM_QUERY_RE.fullmatch(q) or src not in _ADM_SOURCES:
        return web.json_response({"error": "bad request"}, status=400)
    res = await _adm_cli(p, ["skills", "search", "--source", src, "--limit", lim, "--json", "--", q], _ADM_TIMEOUT_READ)
    data, err = _adm_parse_json(res)
    if err:
        return web.json_response({"error": err}, status=502)
    if isinstance(data, list):
        await _adm_add_installs(data, q, lim)
    return web.json_response({"results": data})


def _adm_targets(body):
    profs = body.get("profiles")
    if profs == "all":
        return _adm_profiles_all()
    if not isinstance(profs, list) or not profs or len(profs) > 64:
        return None
    if not all(isinstance(x, str) and profile_ok(x) for x in profs):
        return None
    return profs


async def _adm_write_each(profiles, args):
    results = {}
    for p in profiles:
        res = await _adm_cli(p, args, _ADM_TIMEOUT_WRITE)
        results[p] = {"ok": res.get("ok", False), "error": res.get("error") or (res.get("stderr") or "")[-500:],
                      "output": res.get("output", "")[-2000:]}
    return web.json_response({"results": results})


async def adm_skills_install(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    ident = body.get("identifier") if body else None
    if profs is None or not isinstance(ident, str) or not _ADM_SKILL_ID_RE.fullmatch(ident):
        return web.json_response({"error": "bad request"}, status=400)
    return await _adm_write_each(profs, ["skills", "install", ident, "--yes"])


async def adm_skills_uninstall(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    name = body.get("name") if body else None
    if profs is None or not isinstance(name, str) or not _ADM_NAME_RE.fullmatch(name):
        return web.json_response({"error": "bad request"}, status=400)
    return await _adm_write_each(profs, ["skills", "uninstall", name, "--yes"])


async def adm_skills_update(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    name = body.get("name") if body else None
    if profs is None or (name is not None and (not isinstance(name, str) or not _ADM_NAME_RE.fullmatch(name))):
        return web.json_response({"error": "bad request"}, status=400)
    return await _adm_write_each(profs, ["skills", "update"] + ([name] if name else []))


async def adm_plugins_list(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p = _adm_profile_arg(req)
    if p is None:
        return web.json_response({"error": "unknown profile"}, status=400)
    data, err = _adm_parse_json(await _adm_cli(p, ["plugins", "list", "--json"], _ADM_TIMEOUT_READ))
    if err:
        return web.json_response({"error": err}, status=502)
    return web.json_response({"plugins": data})


_ADM_REGISTER_RE = re.compile(r"\b(?:ctx\.)?(register_[a-z_]+)\(")


async def adm_plugins_detail(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p, name = _adm_profile_arg(req), req.query.get("name", "")
    if p is None or not _ADM_NAME_RE.fullmatch(name):
        return web.json_response({"error": "bad request"}, status=400)
    pdir = _adm_find_plugin_dir(p, name)
    if pdir is None:
        return web.json_response({"error": "plugin not found"}, status=404)
    regs = []
    for rel in _adm_list_files(pdir):
        if not rel.endswith(".py") or rel.startswith("tests/") or "/tests/" in rel:
            continue
        text = _adm_read_text(pdir / rel, 256 * 1024)
        for m in sorted(set(_ADM_REGISTER_RE.findall(text))):
            regs.append({"kind": m, "file": rel})
    readme = pdir / "README.md"
    return web.json_response({
        "name": name, "manifest": _adm_read_text(pdir / "plugin.yaml", 16 * 1024),
        "readme": _adm_read_text(readme, 128 * 1024) if readme.is_file() else "",
        "registers": regs, "files": _adm_list_files(pdir), "path": pdir.as_posix(),
        "dashboard": (pdir / "dashboard" / "manifest.json").is_file()})


async def adm_plugins_search(req):
    if (d := _adm_deny(req)) is not None:
        return d
    p, q = _adm_profile_arg(req), req.query.get("q", "")
    if p is None or not _ADM_QUERY_RE.fullmatch(q):
        return web.json_response({"error": "bad request"}, status=400)
    data, err = _adm_parse_json(await _adm_cli(p, ["plugins", "search", "--json", "--", q], _ADM_TIMEOUT_READ))
    if err:
        return web.json_response({"error": err}, status=502)
    return web.json_response({"results": data})


async def adm_plugins_install(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    ident = body.get("identifier") if body else None
    enable = body.get("enable", True) if body else None
    if profs is None or not isinstance(ident, str) or not _ADM_PLUGIN_ID_RE.fullmatch(ident) or not isinstance(enable, bool):
        return web.json_response({"error": "bad request"}, status=400)
    # --no-deps: the phone never triggers a pip install; the response says so and the user can run it on the PC.
    args = ["plugins", "install", ident, "--no-deps", "--enable" if enable else "--no-enable"]
    return await _adm_write_each(profs, args)


async def adm_plugins_enable(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    name, enabled = (body.get("name"), body.get("enabled")) if body else (None, None)
    if profs is None or not isinstance(name, str) or not _ADM_NAME_RE.fullmatch(name) or not isinstance(enabled, bool):
        return web.json_response({"error": "bad request"}, status=400)
    args = (["plugins", "enable", name, "--no-allow-tool-override"] if enabled else ["plugins", "disable", name])
    return await _adm_write_each(profs, args)


async def adm_plugins_remove(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    profs = _adm_targets(body) if body else None
    name = body.get("name") if body else None
    if profs is None or not isinstance(name, str) or not _ADM_NAME_RE.fullmatch(name):
        return web.json_response({"error": "bad request"}, status=400)
    return await _adm_write_each(profs, ["plugins", "remove", name])


_PROF_JOBS = {}


async def _prof_create_job(jid, name, src, sessions, memory):
    job = _PROF_JOBS[jid]
    home = HERMES_HOME / "profiles" / name
    try:
        args = ["profile", "create", name, "--no-alias"]
        if src is not None:
            args += (["--clone-all"] if sessions else ["--clone"]) + ["--clone-from", src]
        res = await _adm_cli("default", args, 900)
        if not res.get("ok") and not (home / "config.yaml").exists():
            res = await _adm_cli("default", args, 900)          # the CLI hands the create to the running gateway; one retry if that dropped
        if not res.get("ok") and not (home / "config.yaml").exists():
            raise RuntimeError(res.get("error") or (res.get("stderr") or res.get("output") or "")[-500:] or "profile create failed")
        if src is not None:
            src_mem, dst_mem = _adm_profile_home(src) / "memories", home / "memories"
            def fix_memory():
                if sessions and not memory and dst_mem.is_dir():
                    for f in dst_mem.iterdir():
                        if f.is_file():
                            f.unlink()
                elif memory and not sessions and src_mem.is_dir():
                    dst_mem.mkdir(exist_ok=True)
                    for f in src_mem.iterdir():
                        if f.is_file():
                            shutil.copy2(f, dst_mem / f.name)
            await asyncio.get_running_loop().run_in_executor(None, fix_memory)
        job["state"] = "done"
    except Exception as e:
        job["state"] = "error"
        job["error"] = str(e)[:600]


async def adm_profile_create(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _adm_body(req)
    name = body.get("name") if body else None
    src = body.get("clone_from") if body else None
    if not isinstance(name, str) or not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", name) or name == "default":
        return web.json_response({"error": "bad profile name (lowercase letters, digits, - and _)"}, status=400)
    if (HERMES_HOME / "profiles" / name).exists():
        return web.json_response({"error": "profile already exists"}, status=409)
    if src is not None and (not isinstance(src, str) or not profile_ok(src)):
        return web.json_response({"error": "unknown source profile"}, status=400)
    jid = secrets.token_hex(8)
    _PROF_JOBS[jid] = {"state": "running"}
    for k in list(_PROF_JOBS)[:-20]:
        _PROF_JOBS.pop(k, None)
    asyncio.get_running_loop().create_task(_prof_create_job(jid, name, src, bool(body.get("sessions")), bool(body.get("memory"))))
    return web.json_response({"job": jid, "name": name}, status=202)


async def adm_profile_job(req):
    if (d := _adm_deny(req)) is not None:
        return d
    job = _PROF_JOBS.get(req.query.get("id", ""))
    if job is None:
        return web.json_response({"error": "unknown job"}, status=404)
    return web.json_response(job)


# ---- Clone items between profiles / hosts: sessions (+ config) are exported as JSON and imported by the client.
_CLONE_MAX = 256 * 1024 * 1024
_CLONE_SKIP = {"runtime_revision", "runtime_generation", "handoff_state", "handoff_platform", "handoff_error",
               "session_key", "chat_id", "chat_type", "thread_id", "user_id", "parent_session_id"}


async def _clone_body(req):
    buf = bytearray()
    async for chunk in req.content.iter_chunked(1 << 20):
        buf += chunk
        if len(buf) > _CLONE_MAX:
            return None
    try:
        body = json.loads(buf.decode("utf-8") or "null")
    except Exception:
        return None
    return body if isinstance(body, dict) else None


def _clone_enc(v):
    return {"$b64": base64.b64encode(v).decode("ascii")} if isinstance(v, (bytes, bytearray)) else v


def _clone_dec(v):
    return base64.b64decode(v["$b64"]) if isinstance(v, dict) and "$b64" in v else v


def _clone_export_sync(profile, ids, want_config):
    import sqlite3
    home = _adm_profile_home(profile)
    out = {"sessions": [], "prompts": {}, "config": None}
    if want_config and (home / "config.yaml").is_file():
        out["config"] = (home / "config.yaml").read_text(encoding="utf-8")
    if ids:
        db = sqlite3.connect(f"file:{(home / 'state.db').as_posix()}?mode=ro", uri=True, timeout=30)
        db.row_factory = sqlite3.Row
        try:
            for sid in ids:
                r = db.execute("SELECT * FROM sessions WHERE id=?", (sid,)).fetchone()
                if r is None:
                    continue
                row = {k: _clone_enc(r[k]) for k in r.keys()}
                msgs = [{k: _clone_enc(m[k]) for k in m.keys() if k not in ("id", "session_id")}
                        for m in db.execute("SELECT * FROM messages WHERE session_id=? ORDER BY id", (sid,))]
                h = row.get("system_prompt_hash")
                if h and h not in out["prompts"]:
                    pr = db.execute("SELECT prompt FROM system_prompts WHERE hash=?", (h,)).fetchone()
                    if pr:
                        out["prompts"][h] = pr[0]
                out["sessions"].append({"row": row, "messages": msgs})
        finally:
            db.close()
    return out


def _clone_import_sync(profile, bundle, cwd):
    import sqlite3, uuid
    home = _adm_profile_home(profile)
    done = {"sessions": 0, "messages": 0, "config": False, "ids": []}
    if bundle.get("config") is not None:
        cfg = home / "config.yaml"
        if cfg.is_file():
            shutil.copy2(cfg, home / "config.yaml.bak-clone")
        cfg.write_text(bundle["config"], encoding="utf-8")
        done["config"] = True
    sess = bundle.get("sessions") or []
    if not sess:
        return done
    db = sqlite3.connect((home / "state.db").as_posix(), timeout=60)
    try:
        db.execute("PRAGMA busy_timeout=60000")
        scols = {r[1] for r in db.execute("PRAGMA table_info(sessions)")}
        mcols = {r[1] for r in db.execute("PRAGMA table_info(messages)")}
        db.execute("BEGIN IMMEDIATE")
        for h, pr in (bundle.get("prompts") or {}).items():
            db.execute("INSERT OR IGNORE INTO system_prompts(hash, prompt) VALUES(?,?)", (h, pr))
        for item in sess:
            row = {k: _clone_dec(v) for k, v in item["row"].items()}
            nid = f"{row['id']}_c{secrets.token_hex(2)}"
            row["id"] = nid
            for k in _CLONE_SKIP:
                row.pop(k, None)
            if cwd is not None:
                row["cwd"] = cwd
            row["profile_name"] = None if profile == "default" else profile
            row["pinned"] = 0
            row["archived"] = 0
            t = row.get("title")
            if t:
                base, n = f"{t} (copy)", 1
                cand = base
                while db.execute("SELECT 1 FROM sessions WHERE title=?", (cand,)).fetchone():
                    n += 1
                    cand = f"{base} {n}"
                row["title"] = cand
            cols = [k for k in row if k in scols]
            db.execute(f"INSERT INTO sessions({','.join(cols)}) VALUES({','.join('?' * len(cols))})", [row[k] for k in cols])
            uidmap = {}
            for m in item["messages"]:
                if m.get("message_uid"):
                    uidmap[m["message_uid"]] = uuid.uuid4().hex
            for m in item["messages"]:
                m = {k: _clone_dec(v) for k, v in m.items()}
                m["session_id"] = nid
                m["display_order"] = None
                m["display_identity"] = None
                for k in ("message_uid", "tool_call_uids", "tool_call_uid", "absorbed_message_uids"):
                    v = m.get(k)
                    if isinstance(v, str):
                        for old, new in uidmap.items():
                            v = v.replace(old, new)
                        m[k] = v
                cols = [k for k in m if k in mcols]
                db.execute(f"INSERT INTO messages({','.join(cols)}) VALUES({','.join('?' * len(cols))})", [m[k] for k in cols])
                done["messages"] += 1
            done["sessions"] += 1
            done["ids"].append(nid)
        db.execute("COMMIT")
    except Exception:
        try:
            db.execute("ROLLBACK")
        except Exception:
            pass
        raise
    finally:
        db.close()
    return done


async def adm_clone_export(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _clone_body(req)
    prof = body.get("profile") if body else None
    ids = body.get("sessions") or [] if body else []
    if not isinstance(prof, str) or not profile_ok(prof) or not isinstance(ids, list) or not all(isinstance(i, str) for i in ids):
        return web.json_response({"error": "bad request"}, status=400)
    try:
        out = await asyncio.wait_for(asyncio.get_running_loop().run_in_executor(None, _clone_export_sync, prof, ids, bool(body.get("config"))), 120)
    except Exception as e:
        return web.json_response({"error": f"export failed: {type(e).__name__}"}, status=500)
    return web.json_response(out)


async def adm_clone_import(req):
    if (d := _adm_deny(req)) is not None:
        return d
    body = await _clone_body(req)
    prof = body.get("profile") if body else None
    bundle = body.get("bundle") if body else None
    cwd = body.get("cwd") if body else None
    if not isinstance(prof, str) or not profile_ok(prof) or not isinstance(bundle, dict) or not (cwd is None or isinstance(cwd, str)):
        return web.json_response({"error": "bad request"}, status=400)
    try:
        out = await asyncio.wait_for(asyncio.get_running_loop().run_in_executor(None, _clone_import_sync, prof, bundle, cwd), 180)
    except Exception as e:
        return web.json_response({"error": f"import failed: {type(e).__name__}: {e}"[:300]}, status=500)
    return web.json_response(out)



def _admin_routes(app):
    app.router.add_post("/admin/clone/export", adm_clone_export)
    app.router.add_post("/admin/clone/import", adm_clone_import)
    app.router.add_post("/admin/profiles/create", adm_profile_create)
    app.router.add_get("/admin/profiles/job", adm_profile_job)
    app.router.add_get("/admin/skills/list", adm_skills_list)
    app.router.add_get("/admin/skills/detail", adm_skills_detail)
    app.router.add_get("/admin/skills/file", adm_skills_file)
    app.router.add_get("/admin/skills/search", adm_skills_search)
    app.router.add_post("/admin/skills/install", adm_skills_install)
    app.router.add_post("/admin/skills/uninstall", adm_skills_uninstall)
    app.router.add_post("/admin/skills/update", adm_skills_update)
    app.router.add_get("/admin/plugins/list", adm_plugins_list)
    app.router.add_get("/admin/plugins/detail", adm_plugins_detail)
    app.router.add_get("/admin/plugins/search", adm_plugins_search)
    app.router.add_post("/admin/plugins/install", adm_plugins_install)
    app.router.add_post("/admin/plugins/enable", adm_plugins_enable)
    app.router.add_post("/admin/plugins/remove", adm_plugins_remove)



# ---------------------------------------------------------------- pairing: one-time codes -> per-device tokens
# A phone claims a short-lived, single-use code (POST /pair/claim: no auth, the code is the credential, rate limited)
# and gets its own token (hdt_...). Tokens are stored only as SHA-256 hashes in paired-devices.json (next to the other
# relay state). The relay accepts no other credential. /pair/new, /pair/cancel, /pair/devices* and /gateway/check
# answer only to this PC (loopback): the tray and the installer call them. Protocol: pair_protocol.md.
PAIR_FILE = Path(os.environ.get("RELAY_PAIR_FILE") or HERMES_HOME / "launchers" / "paired-devices.json")
PAIR_TTL = 300                 # seconds a pairing code stays valid
PAIR_MAX_PENDING = 5           # open codes at once (the oldest is dropped)
CLAIM_WINDOW = 600             # seconds over which failed claims are counted
CLAIM_MAX_FAILS = 10           # failed claims from one client IP per window -> 429
CLAIM_MAX_FAILS_ALL = 60       # failed claims from all clients per window -> 429
_PAIR_LOCK = threading.Lock()
_PAIR_PENDING = []             # [{"hash": sha256 of the normalised code, "exp": epoch}]
_PAIR_FAILS = {}               # client ip ("*" = all clients) -> [epoch of each failed claim]
_PAIR_STATE = None             # {"host_id", "devices": [{id, name, platform, paired_at, last_seen, token_hash}]}
_PAIR_SEEN_SAVED = {}          # device id -> epoch of its last last_seen write (throttled to once a minute)
_DEV_SOCKS = {}                # device id -> open phone WebSockets (closed on revoke)
_CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"   # no 0, O, 1, I


def _sha(s: str) -> str:
    return hashlib.sha256(s.encode("utf-8")).hexdigest()


def _iso(ts: float) -> str:
    from datetime import datetime, timezone
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _clean_label(v, default: str, limit: int = 64) -> str:
    s = re.sub(r"[\x00-\x1f\x7f]", "", str(v or "")).strip()[:limit]
    return s or default


def _pair_save() -> None:
    tmp = PAIR_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(_PAIR_STATE, indent=1), encoding="utf-8")
    os.replace(tmp, PAIR_FILE)


def _pair_load() -> dict:
    global _PAIR_STATE
    if _PAIR_STATE is None:
        try:
            st = json.loads(PAIR_FILE.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            st = {}
        st.setdefault("devices", [])
        fresh = not st.get("host_id")
        if fresh:
            st["host_id"] = secrets.token_hex(16)     # stable per PC: a phone keeps one host across address changes
        _PAIR_STATE = st
        if fresh:
            _pair_save()
    return _PAIR_STATE


def _auth_id(req):
    """The paired device a request comes from (its id), or None = refused. Only per-device tokens (hdt_...) pass.
    Compares in constant time against every stored token hash (no early exit)."""
    auth = req.headers.get("Authorization", "")
    if not auth.startswith("Bearer "):
        return None
    tok = auth[7:].strip()
    if not tok.startswith("hdt_"):
        return None
    h = _sha(tok).encode("ascii")
    hit = None
    for d in _pair_load()["devices"]:
        if hmac.compare_digest(str(d.get("token_hash", "")).encode("ascii", "replace"), h):
            hit = d
    if hit is None:
        return None
    _pair_seen(hit)
    return hit["id"]


def _pair_seen(dev: dict) -> None:
    now = time.time()
    dev["last_seen"] = _iso(now)
    if now - _PAIR_SEEN_SAVED.get(dev["id"], 0) >= 60:
        _PAIR_SEEN_SAVED[dev["id"]] = now
        try:
            _pair_save()
        except OSError:
            log.warning("could not write %s", PAIR_FILE.name)


def _dev_track(dev, ws, on: bool) -> None:
    if not dev:
        return
    if on:
        _DEV_SOCKS.setdefault(dev, set()).add(ws)
    else:
        s = _DEV_SOCKS.get(dev)
        if s is not None:
            s.discard(ws)
            if not s:
                _DEV_SOCKS.pop(dev, None)


def _code_norm(c) -> str:
    return re.sub(r"[\s-]", "", str(c or "")).upper()


def _code_new() -> str:
    raw = "".join(secrets.choice(_CODE_ALPHABET) for _ in range(8))
    return raw[:4] + "-" + raw[4:]


def _pair_prune(now: float) -> None:
    _PAIR_PENDING[:] = [p for p in _PAIR_PENDING if p["exp"] > now]


def _tailscale_ips() -> list:
    exe = shutil.which("tailscale") or os.path.join(os.environ.get("ProgramFiles", r"C:\Program Files"), "Tailscale", "tailscale.exe")
    try:
        r = subprocess.run([exe, "ip", "-4"], capture_output=True, text=True, timeout=5, creationflags=NO_WINDOW)
        return [x.strip() for x in r.stdout.splitlines() if x.strip()]
    except (OSError, subprocess.SubprocessError):
        return []


def _pair_addresses() -> list:
    """Every URL a phone can use for this PC, best first: Tailscale, then LAN (hotspot included), then the host name."""
    import ipaddress
    cgnat = ipaddress.ip_network("100.64.0.0/10")
    ts = []
    for ip in _tailscale_ips():
        try:
            if ipaddress.ip_address(ip) in cgnat and ip not in ts:
                ts.append(ip)
        except ValueError:
            pass
    out = [f"http://{ip}:{PORT}" for ip in ts + _lan_ips()]
    out.append(f"http://{socket.gethostname()}:{PORT}")
    seen = []
    for a in out:
        if a not in seen:
            seen.append(a)
    return seen


def _pair_link(code: str, host_id: str, host_name: str, addrs: list) -> str:
    q = [("v", "2"), ("code", code), ("host", host_id), ("name", host_name)] + [("addr", a) for a in addrs]
    return "hermes://pair?" + urlencode(q)


def _qr_png_b64(data: str):
    """QR as base64 PNG via segno (pure Python, shipped in launchers\\pylib). Returns (png_b64, None) or (None, reason)."""
    try:
        pyl = str(HERMES_HOME / "launchers" / "pylib")
        if pyl not in sys.path:
            sys.path.append(pyl)
        import segno
        buf = io.BytesIO()
        segno.make(data, error="m").save(buf, kind="png", scale=6, border=2, dark="#000", light="#fff")
        return base64.b64encode(buf.getvalue()).decode("ascii"), None
    except Exception as e:
        return None, f"qr unavailable: {e}"


async def _json_body(req) -> dict:
    try:
        b = await req.json()
    except Exception:
        return {}
    return b if isinstance(b, dict) else {}


def _local_only(req):
    return None if _conn_kind(req.remote or "") == "local" else web.json_response({"error": "forbidden"}, status=403)


async def pair_new(req: web.Request):
    """POST /pair/new (this PC only): a fresh one-time code, its link, every address, and a QR PNG."""
    deny = _local_only(req)
    if deny is not None:
        return deny
    now = time.time()
    code = _code_new()
    with _PAIR_LOCK:
        _pair_prune(now)
        while len(_PAIR_PENDING) >= PAIR_MAX_PENDING:
            _PAIR_PENDING.pop(0)
        _PAIR_PENDING.append({"hash": _sha(_code_norm(code)), "exp": now + PAIR_TTL})
    st = await _io(_pair_load)
    host_name = socket.gethostname()
    addrs = await _io(_pair_addresses)
    link = _pair_link(code, st["host_id"], host_name, addrs)
    qr, qr_err = await _io(_qr_png_b64, link)
    return web.json_response({
        "code": code, "expires_in": PAIR_TTL, "expires_at": _iso(now + PAIR_TTL),
        "link": link, "qr_png": qr, "qr_error": qr_err,
        "host": {"id": st["host_id"], "name": host_name, "addresses": addrs},
    })


async def pair_cancel(req: web.Request):
    """POST /pair/cancel {code} (this PC only): withdraw an unclaimed code (the tray calls this when its window closes)."""
    deny = _local_only(req)
    if deny is not None:
        return deny
    body = await _json_body(req)
    h = _sha(_code_norm(body.get("code"))).encode("ascii")
    with _PAIR_LOCK:
        before = len(_PAIR_PENDING)
        _PAIR_PENDING[:] = [p for p in _PAIR_PENDING if not hmac.compare_digest(p["hash"].encode("ascii"), h)]
        cancelled = len(_PAIR_PENDING) != before
    return web.json_response({"ok": True, "cancelled": cancelled})


def _claim_blocked(ip: str, now: float) -> bool:
    for k in (ip, "*"):
        _PAIR_FAILS[k] = [t for t in _PAIR_FAILS.get(k, []) if now - t < CLAIM_WINDOW]
    if len(_PAIR_FAILS) > 1000:
        _PAIR_FAILS.clear()
    return len(_PAIR_FAILS.get(ip, [])) >= CLAIM_MAX_FAILS or len(_PAIR_FAILS.get("*", [])) >= CLAIM_MAX_FAILS_ALL


def _claim_fail(ip: str, now: float) -> None:
    for k in (ip, "*"):
        _PAIR_FAILS.setdefault(k, []).append(now)


async def pair_claim(req: web.Request):
    """POST /pair/claim {code, device_name, platform} (no auth: the code is the credential) -> {token, device_id, host}.
    Single use, expires after PAIR_TTL. Failed claims are rate limited per client IP (and overall)."""
    ip = req.remote or "?"
    now = time.time()
    if _claim_blocked(ip, now):
        return web.json_response({"error": "rate_limited"}, status=429, headers={"Retry-After": str(CLAIM_WINDOW)})
    body = await _json_body(req)
    code = _code_norm(body.get("code"))
    name = _clean_label(body.get("device_name"), "Android")
    platform = _clean_label(body.get("platform"), "android", 32).lower()
    h = _sha(code).encode("ascii") if code else b""
    with _PAIR_LOCK:
        _pair_prune(now)
        match = None
        for p in _PAIR_PENDING:   # every entry is compared, no early exit
            if code and hmac.compare_digest(p["hash"].encode("ascii"), h):
                match = p
        if match is None:
            _claim_fail(ip, now)
            return web.json_response({"error": "invalid_or_expired_code"}, status=401)
        _PAIR_PENDING.remove(match)
        token = "hdt_" + secrets.token_urlsafe(32)
        dev = {"id": "d" + secrets.token_hex(4), "name": name, "platform": platform, "paired_at": _iso(now),
               "last_seen": _iso(now), "token_hash": _sha(token)}
        st = _pair_load()
        st["devices"].append(dev)
        _pair_save()
    addrs = await _io(_pair_addresses)
    log.info("paired device %s (%s) from %s", dev["id"], platform, ip)
    return web.json_response({
        "token": token, "device_id": dev["id"], "protocol": 2, "relay": "hermes-phone-relay",
        "host": {"id": st["host_id"], "name": socket.gethostname(), "addresses": addrs},
    })


async def pair_devices(req: web.Request):
    """GET /pair/devices (this PC only): paired devices, newest first. Never returns token hashes."""
    deny = _local_only(req)
    if deny is not None:
        return deny
    st = await _io(_pair_load)
    devs = [{k: d.get(k) for k in ("id", "name", "platform", "paired_at", "last_seen")} for d in st["devices"]]
    devs.sort(key=lambda d: d.get("paired_at") or "", reverse=True)
    return web.json_response({"host": {"id": st["host_id"], "name": socket.gethostname()}, "devices": devs})


async def pair_revoke(req: web.Request):
    """POST /pair/devices/revoke {id} (this PC only): the token stops working at once; open sockets are closed."""
    deny = _local_only(req)
    if deny is not None:
        return deny
    body = await _json_body(req)
    did = str(body.get("id") or "")
    with _PAIR_LOCK:
        st = _pair_load()
        before = len(st["devices"])
        st["devices"] = [d for d in st["devices"] if d.get("id") != did]
        removed = len(st["devices"]) != before
        if removed:
            _pair_save()
    closed = 0
    if removed:
        for ws in list(_DEV_SOCKS.pop(did, set())):
            asyncio.ensure_future(ws.close(code=4401, message=b"revoked"))
            closed += 1
        log.info("revoked device %s (%d socket(s) closed)", did, closed)
    return web.json_response({"ok": True, "revoked": removed, "sockets_closed": closed})


async def gateway_check(req: web.Request):
    """GET /gateway/check (this PC only): can the relay mint a gateway ticket? For the tray's gateway light."""
    deny = _local_only(req)
    if deny is not None:
        return deny
    try:
        await TICKETS.ticket("default")
    except Exception as e:
        return web.json_response({"ok": False, "error": str(e)[:200]})
    return web.json_response({"ok": True})


def _pair_routes(app):
    app.router.add_post("/pair/new", pair_new)
    app.router.add_post("/pair/cancel", pair_cancel)
    app.router.add_post("/pair/claim", pair_claim)
    app.router.add_get("/pair/devices", pair_devices)
    app.router.add_post("/pair/devices/revoke", pair_revoke)
    app.router.add_get("/gateway/check", gateway_check)


def main():
    global _IO_POOL
    from concurrent.futures import ThreadPoolExecutor
    _IO_POOL = ThreadPoolExecutor(max_workers=IO_THREADS, thread_name_prefix="relay-io")
    threading.Thread(target=_stats_loop, daemon=True).start()
    threading.Thread(target=_power_loop, daemon=True).start()   # PC power estimate ticker (see _power_loop)
    app = web.Application(middlewares=[_track_clients])
    app.router.add_get("/health", health)
    app.router.add_get("/_clients", clients_get)
    app.router.add_get("/ws", ws_handler)
    app.router.add_route("*", "/api/{tail:.*}", http_proxy)
    app.router.add_get("/app/{app}/{what}", app_files)
    app.router.add_get("/fs/download", fs_download)
    app.router.add_post("/fs/upload", fs_upload)
    app.router.add_post("/fs/{op}", fs_op)
    app.router.add_post("/vdisplay/shot", vdisplay_shot)
    app.router.add_post("/vdisplay/{op}", vdisplay_op)
    app.router.add_post("/pc/keys", pc_keys)
    app.router.add_get("/elevate/pending", elevate_pending)
    app.router.add_post("/tabs", tabs_report)
    app.router.add_get("/tabs", tabs_list)
    app.router.add_get("/stats", stats_get)
    app.router.add_post("/stats", stats_put)
    app.router.add_post("/elevate/{op}/{id}", elevate_decide)
    app.router.add_get("/outbox", outbox_list)
    app.router.add_post("/outbox/send", outbox_send)
    app.router.add_route("*", "/outbox/{name}", outbox_item)
    app.router.add_post("/upload/init", upload_init)
    app.router.add_post("/upload/{id}/done", upload_done)
    app.router.add_route("*", "/upload/{id}", upload_chunk)
    app.router.add_route("*", "/config/context", config_context)
    app.router.add_route("*", "/config/models", config_models)
    app.router.add_get("/config/push", push_config)
    app.router.add_post("/config/push", push_config)
    app.router.add_post("/config/push/test", push_test)
    app.router.add_route("*", "/config/delegation", config_delegation)
    app.router.add_route("*", "/config/delegation/advanced", config_delegation_advanced)
    app.router.add_get("/pc/stats", pc_stats)
    app.router.add_get("/pc/power/history", pc_power_history)
    app.router.add_get("/lan", lan_info)
    app.router.add_post("/pc/restart/{what}", pc_restart)
    app.router.add_post("/pc/power/{what}", pc_power)
    app.router.add_post("/bgtasks", bgtasks)
    app.router.add_get("/dash/{tail:.*}", dash_proxy)
    app.router.add_put("/dash/{tail:.*}", dash_write)
    _admin_routes(app)
    _pair_routes(app)
    app.on_startup.append(_watchdog)
    app.on_startup.append(_push_start)
    import time
    while True:  # the Tailscale IP can be unbindable for a while (boot, resume from sleep): retry
        try:
            log.info("relay listening on %s:%s", HOST, PORT)
            web.run_app(app, host=HOST, port=PORT, print=None)
            return
        except OSError as e:
            log.warning("bind %s:%s failed (%s); retrying in 30s", HOST, PORT, e)
            time.sleep(30)
            app = web.Application(middlewares=[_track_clients])
            app.router.add_get("/health", health)
            app.router.add_get("/_clients", clients_get)
            app.router.add_get("/ws", ws_handler)
            app.router.add_route("*", "/api/{tail:.*}", http_proxy)
            app.router.add_get("/app/{app}/{what}", app_files)
            app.router.add_get("/fs/download", fs_download)
            app.router.add_post("/fs/upload", fs_upload)
            app.router.add_post("/fs/{op}", fs_op)
            app.router.add_post("/vdisplay/shot", vdisplay_shot)
            app.router.add_post("/vdisplay/{op}", vdisplay_op)
            app.router.add_post("/pc/keys", pc_keys)
            app.router.add_get("/elevate/pending", elevate_pending)
            app.router.add_post("/tabs", tabs_report)
            app.router.add_get("/tabs", tabs_list)
            app.router.add_get("/stats", stats_get)
            app.router.add_post("/stats", stats_put)
            app.router.add_post("/elevate/{op}/{id}", elevate_decide)
            app.router.add_get("/outbox", outbox_list)
            app.router.add_post("/outbox/send", outbox_send)
            app.router.add_route("*", "/outbox/{name}", outbox_item)
            app.router.add_post("/upload/init", upload_init)
            app.router.add_post("/upload/{id}/done", upload_done)
            app.router.add_route("*", "/upload/{id}", upload_chunk)
            app.router.add_route("*", "/config/context", config_context)
            app.router.add_route("*", "/config/models", config_models)
            app.router.add_get("/config/push", push_config)
            app.router.add_post("/config/push", push_config)
            app.router.add_post("/config/push/test", push_test)
            app.router.add_get("/pc/stats", pc_stats)
            app.router.add_get("/pc/power/history", pc_power_history)
            app.router.add_get("/lan", lan_info)
            app.router.add_post("/pc/restart/{what}", pc_restart)
            app.router.add_post("/pc/power/{what}", pc_power)
            app.router.add_post("/bgtasks", bgtasks)
            app.router.add_get("/dash/{tail:.*}", dash_proxy)
            app.router.add_put("/dash/{tail:.*}", dash_write)
            _admin_routes(app)
            _pair_routes(app)
            app.on_startup.append(_watchdog)
            app.on_startup.append(_push_start)


if __name__ == "__main__":
    main()
