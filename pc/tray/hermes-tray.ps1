# Hermes relay tray app (runs as administrator). Starts and keeps running the phone relay,
# the Hermes gateway, the Tailscale daemon and the vdisplay host as its own children, and shows
# a green/yellow/red icon. Started elevated by the "HermesAndroidTray" scheduled task (logon, highest);
# the Start-menu / desktop shortcuts self-elevate through the same task. The Hermes_PhoneRelay
# keep-alive task is disabled by install.ps1 so the tray is the single owner of the relay.
#
# On exit: if no other Hermes process is running (the desktop Hermes.exe, an interactive hermes CLI
# session — excluding the tray's own children and the gateway itself) the gateway and the related
# processes are stopped too; otherwise only the relay (and other tray children) are stopped and the
# gateway is left running for the desktop app / CLI.
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
$ErrorActionPreference = "Continue"

# ---- single instance: global named mutex, checked BEFORE elevation/task start so a second launch exits at once.
# Global\ (not Local\) + try/catch: an elevated owner's mutex may be unopenable (access denied) from a
# non-elevated launcher, which also means "already running".
$created = $false
try {
    $mutex = New-Object System.Threading.Mutex($true, "Global\HermesAndroidTray", [ref]$created)
} catch { exit 0 }
if (-not $created) { exit 0 }    # already running

# ---- run as administrator: re-enter through the elevated scheduled task --------------------------
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    $t = Get-ScheduledTask -TaskName "HermesAndroidTray" -ErrorAction SilentlyContinue
    if ($t) {
        # release our mutex first so the elevated task instance can take it
        try { $mutex.ReleaseMutex(); $mutex.Dispose() } catch {}
        Start-ScheduledTask -TaskName "HermesAndroidTray" | Out-Null; exit 0
    }
    # no task (e.g. started by hand before install): run unprivileged, best effort
}

# (mutex already held from the single-instance guard above)

$HH      = Join-Path $env:LOCALAPPDATA "hermes"
$Launch  = Join-Path $HH "launchers"
$Log     = Join-Path $Launch "phone-relay.log"
$Port    = 8643
$RunKey  = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
$RunName = "HermesAndroidTray"
$Task    = "HermesAndroidTray"
$Vbs     = Join-Path $Launch "hermes-tray.vbs"
$TsFix   = Join-Path $Launch "tailscale-connect.ps1"
$TsRes   = Join-Path $Launch "tailscale-connect.result"
$Hermes  = Join-Path $HH "bin\hermes.exe"
$PyW     = Join-Path $HH "hermes-agent\venv\Scripts\pythonw.exe"
$RelayPy = Join-Path $Launch "hermes-phone-relay.py"
$VdState = Join-Path $HH "vdisplay"
$VdCli   = Join-Path $Launch "hermes-vdisplay.py"

# zh UI when Windows is Chinese
$zh = (Get-UICulture).Name -like "zh*"
function T($en, $cn) { if ($zh) { $cn } else { $en } }

# Persisted tray toggles (%LOCALAPPDATA%\hermes\tray-settings.json). Defaults: Tailscale auto start ON, hotspot OFF.
$SetFile = Join-Path $HH "tray-settings.json"
function Get-Setting($name, $default) {
    try { $j = Get-Content $SetFile -Raw -ErrorAction Stop | ConvertFrom-Json; if ($null -ne $j.$name) { return [bool]$j.$name } } catch {}
    $default
}
function Set-Setting($name, [bool]$value) {
    $h = @{}
    try { (Get-Content $SetFile -Raw -ErrorAction Stop | ConvertFrom-Json).PSObject.Properties | ForEach-Object { $h[$_.Name] = $_.Value } } catch {}
    $h[$name] = $value
    try { ($h | ConvertTo-Json) | Set-Content $SetFile -Encoding UTF8 } catch {}
}
$script:AutoTs = Get-Setting "autoTailscale" $true
$script:AutoHotspot = Get-Setting "autoHotspot" $false
$HsPs   = Join-Path $Launch "hotspot.ps1"
$HsRes  = Join-Path $Launch "hotspot.result"

# Last-resort drawn icon, used only when hermes-relay.ico is missing or unreadable so the tray still starts.
function New-BaseBitmap([int]$n) {
    $bmp = New-Object System.Drawing.Bitmap $n, $n
    $g = [System.Drawing.Graphics]::FromImage($bmp); $g.SmoothingMode = "AntiAlias"; $g.TextRenderingHint = "AntiAliasGridFit"
    $u = $n / 32.0
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath; $r = 7 * $u; $d = 2 * $r
    $path.AddArc(0, 0, $d, $d, 180, 90); $path.AddArc($n - $d, 0, $d, $d, 270, 90)
    $path.AddArc($n - $d, $n - $d, $d, $d, 0, 90); $path.AddArc(0, $n - $d, $d, $d, 90, 90); $path.CloseFigure()
    $g.FillPath([System.Drawing.Brushes]::Black, $path)
    $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(150, 255, 255, 255)), (1.4 * $u)
    $g.DrawRectangle($pen, 4 * $u, 5 * $u, 24 * $u, 16 * $u)                 # monitor
    $g.DrawLine($pen, 16 * $u, 21 * $u, 16 * $u, 25 * $u); $g.DrawLine($pen, 10 * $u, 26 * $u, 22 * $u, 26 * $u)   # stand, base
    $f = New-Object System.Drawing.Font("Segoe UI", (11 * $u), [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
    $sf = New-Object System.Drawing.StringFormat; $sf.Alignment = "Center"; $sf.LineAlignment = "Center"
    $g.DrawString("H", $f, [System.Drawing.Brushes]::White, (New-Object System.Drawing.RectangleF 0, (4.5 * $u), $n, (17 * $u)), $sf)
    $g.Dispose(); $bmp
}
# Relay icon (hermes-relay.ico, copied next to this script by install.ps1); the status dot is drawn on it.
# Missing or unreadable file -> the drawn icon above, so the tray still starts.
$RelayIco = Join-Path $Launch "hermes-relay.ico"
function Get-RelayBitmap([int]$n) {
    # The PNG entry closest to n (requests above 64 px take the 256 entry) (the .ico has 16/20/24/32/48/64/256; 128 takes 256). System.Drawing.Icon cannot decode the
    # entries above 32 px here, so the PNG bytes are read straight from the .ico directory.
    if (Test-Path $RelayIco) {
        try {
            $bytes = [IO.File]::ReadAllBytes($RelayIco); $cnt = [BitConverter]::ToUInt16($bytes, 4); $best = $null
            for ($i = 0; $i -lt $cnt; $i++) {
                $o = 6 + 16 * $i; $w = if ($bytes[$o] -eq 0) { 256 } else { [int]$bytes[$o] }
                $t = if ($n -gt 64) { 256 } else { $n }
                if ($null -eq $best -or [Math]::Abs($w - $t) -lt [Math]::Abs($best.w - $t)) {
                    $best = @{ w = $w; sz = [int][BitConverter]::ToUInt32($bytes, $o + 8); off = [int][BitConverter]::ToUInt32($bytes, $o + 12) } }
            }
            $png = [byte[]]::new($best.sz); [Array]::Copy($bytes, $best.off, $png, 0, $best.sz)
            return (New-Object System.Drawing.Bitmap -ArgumentList (New-Object IO.MemoryStream -ArgumentList (,$png)))
        } catch {}
    }
    New-BaseBitmap $n
}
# Tray icon: the app icon plus a status dot (bottom-right) in the state colour, with a dark rim so it reads on any taskbar.
function New-StatusIcon([System.Drawing.Color]$c) {
    $bmp = Get-RelayBitmap 32
    $g = [System.Drawing.Graphics]::FromImage($bmp); $g.SmoothingMode = "AntiAlias"
    $g.FillEllipse([System.Drawing.Brushes]::Black, 15, 15, 17, 17)
    $g.FillEllipse((New-Object System.Drawing.SolidBrush $c), 17, 17, 13, 13)
    $g.Dispose()
    [System.Drawing.Icon]::FromHandle($bmp.GetHicon())
}
$Icons = @{
    ok   = New-StatusIcon ([System.Drawing.Color]::FromArgb(46, 190, 80))
    warn = New-StatusIcon ([System.Drawing.Color]::FromArgb(240, 180, 0))
    bad  = New-StatusIcon ([System.Drawing.Color]::FromArgb(230, 50, 50))
}
try {
    $Ico = $RelayIco
    $sh = New-Object -ComObject WScript.Shell
    foreach ($l in (Join-Path ([Environment]::GetFolderPath("Programs")) "Hermes relay.lnk"), (Join-Path ([Environment]::GetFolderPath("Desktop")) "Hermes relay.lnk")) {
        if (Test-Path $l) { $s = $sh.CreateShortcut($l); if ($s.IconLocation -ne "$Ico,0") { $s.IconLocation = "$Ico,0"; $s.Save() } }
    }
} catch {}

function Check-Relay {
    try { if ((Invoke-RestMethod "http://127.0.0.1:$Port/health" -TimeoutSec 3).status -eq "ok") { return "ok" } } catch {}
    "bad"
}
function Check-Gateway {
    # Loopback-only relay route: the relay mints a gateway ticket itself, so no key is needed here.
    try { if ((Invoke-RestMethod "http://127.0.0.1:$Port/gateway/check" -TimeoutSec 20).ok -eq $true) { return "ok" } } catch {}
    "bad"
}
function Check-Tailscale {
    $ts = Get-Command tailscale -ErrorAction SilentlyContinue
    if (-not $ts) { $ts = Get-Command (Join-Path $env:ProgramFiles "Tailscale\tailscale.exe") -ErrorAction SilentlyContinue }
    if ($ts) {
        try { $j = (& $ts.Source status --json 2>$null | Out-String | ConvertFrom-Json); if ($j.BackendState -eq "Running") { return "ok" } else { return "warn" } } catch {}
    }
    if (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | Where-Object { $_.IPAddress -like "100.*" }) { "ok" } else { "warn" }
}

# ---- child process management -------------------------------------------------------------
# Stop every relay / ticket-server process (filter by name AND command line, never the shell that runs the kill).
function Stop-Relay {
    Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe' OR Name='hermes.exe'" |
        Where-Object { ($_.CommandLine -like "*hermes-phone-relay.py*" -or $_.CommandLine -like "*gateway tickets*") -and $_.ProcessId -ne $PID } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}
function Start-Relay {
    if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) { return }
    Stop-Relay; Start-Sleep -Milliseconds 500
    Start-Process $PyW -ArgumentList "-I", "`"$RelayPy`"" -WorkingDirectory $Launch -WindowStyle Hidden | Out-Null
}
# ---- gateway lifecycle ----------------------------------------------------------------------
# 'gateway ensure' is the documented start (never installs; replaces a stale owner). Exit codes: 0 ready,
# 2 invalid, 3 incompatible, 4 auth/profile mismatch, 5 deadline, 6 draining/update-paused, 7 inaccessible.
# It runs detached so the UI never blocks; its outcome is logged, and Check-Gateway confirms it. Retries use
# backoff 5 s, 15 s, then 60 s for good. Every attempt is logged to phone-relay.log with the [gw] tag.
$script:gwEns = $null; $script:gwTries = 0; $script:gwNext = [datetime]::MinValue
$script:gwVerify = [datetime]::MinValue; $script:gwRecovering = $false; $script:gwFailToast = $false
$GwOut = Join-Path $Launch "gateway-ensure.out"; $GwErr = Join-Path $Launch "gateway-ensure.err"
function Write-GwLog([string]$msg) {
    try { Add-Content -Path $Log -Value ("{0} [gw] {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $msg) } catch {}
}
function Get-GwBackoff {
    $d = @(5, 15, 60); $i = [Math]::Min([Math]::Max($script:gwTries, 1), $d.Count) - 1
    return $d[$i]
}
function Write-GwOutput {
    foreach ($f in $GwOut, $GwErr) {
        if (Test-Path $f) {
            $t = (Get-Content $f -Raw -ErrorAction SilentlyContinue)
            if ($t -and $t.Trim()) {
                $r = $t.Trim() -replace '(?i)(bearer|token|key|secret|password)(["'':=\s]+)\S+', '$1$2<redacted>'
                Write-GwLog ("  " + $r)
            }
        }
    }
}
function Start-GatewayEnsure([string]$why) {
    if ($script:gwEns -and -not $script:gwEns.HasExited) { return }
    $script:gwTries++
    if ($script:gwTries -eq 1) { $script:gwRecovering = $true }
    Write-GwLog "ensure attempt $($script:gwTries) ($why)"
    try {
        $script:gwEns = Start-Process $Hermes -ArgumentList "gateway", "ensure", "--json", "--timeout", "60" -WindowStyle Hidden -PassThru -RedirectStandardOutput $GwOut -RedirectStandardError $GwErr
    } catch {
        $script:gwEns = $null
        Write-GwLog "ensure could not be started: $($_.Exception.Message)"
        Set-GwRetry
    }
}
function Set-GwRetry {
    $s = Get-GwBackoff
    $script:gwNext = (Get-Date).AddSeconds($s)
    Write-GwLog "next attempt in $s s"
    if ($script:gwTries -ge 5 -and -not $script:gwFailToast) {
        $script:gwFailToast = $true
        $toast.Show(8000, "Hermes relay", (T "Gateway could not be started after $($script:gwTries) attempts. See phone-relay.log." "Gateway 连续 $($script:gwTries) 次启动失败，请查看 phone-relay.log。"), "Warning")
    }
}
# Called every second: collect a finished 'ensure'. Exit 0 is not readiness: Update-GatewayRecovery verifies it.
function Watch-GatewayEnsure {
    $p = $script:gwEns
    if (-not $p -or -not $p.HasExited) { return }
    $script:gwEns = $null
    Write-GwLog "ensure exited with code $($p.ExitCode)"
    Write-GwOutput
    if ($p.ExitCode -eq 0) { $script:gwVerify = (Get-Date).AddSeconds(30) }
    else { Set-GwRetry }
}
# Called every Tick with the health check result. Clears the state once the gateway answers; if 'ensure'
# reported ready but the health check still fails after 30 s, counts that as a failed attempt.
function Update-GatewayRecovery([string]$gw) {
    if ($gw -eq "ok") {
        if ($script:gwRecovering) { Write-GwLog "gateway is up (health check ok)" }
        $script:gwRecovering = $false; $script:gwTries = 0; $script:gwFailToast = $false
        $script:gwVerify = [datetime]::MinValue; $script:gwNext = [datetime]::MinValue
        return
    }
    if ($script:gwVerify -gt [datetime]::MinValue -and (Get-Date) -ge $script:gwVerify) {
        $script:gwVerify = [datetime]::MinValue
        Write-GwLog "ensure reported ready, but the health check still fails after 30 s"
        Set-GwRetry
    }
}
function Ensure-Gateway {
    Start-GatewayEnsure "start"
}
function Start-Tailscale {
    if ($script:AutoTs -and (Test-Path $TsFix)) { Start-Process powershell -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", "`"$TsFix`"" -WindowStyle Hidden | Out-Null }
}
# vdisplay daemon: started only when the daemon's own state.json says something is wanted (an agent screen or
# screen-off) but no daemon is running; the daemon exits by itself when nothing is wanted.
function Test-VdisplayWanted {
    $p = Join-Path $VdState "state.json"
    if (-not (Test-Path $p)) { return $false }
    try { $j = Get-Content $p -Raw | ConvertFrom-Json } catch { return $false }
    if ($j.agents -and @($j.agents.PSObject.Properties).Count -gt 0) { return $true }
    if ($j.screen_off -and $j.screen_off.off) { return $true }
    return $false
}
function Test-VdisplayHostAlive {
    $hp = Join-Path $VdState "daemon.json"
    if (Test-Path $hp) {
        try { $dp = [int](Get-Content $hp -Raw | ConvertFrom-Json).pid } catch { return $false }
        return [bool](Get-Process -Id $dp -ErrorAction SilentlyContinue)
    }
    return $false
}
function Ensure-VdisplayHost {
    if (-not (Test-Path $VdCli)) { return }
    if (-not (Test-VdisplayWanted)) { return }
    if (Test-VdisplayHostAlive) { return }
    Start-Process $PyW -ArgumentList "-I", "`\"$VdCli`\"", "_daemon" -WorkingDirectory $Launch -WindowStyle Hidden | Out-Null
}
function Stop-VdisplayHost {
    Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe'" |
        Where-Object { $_.CommandLine -like "*hermes-vdisplay.py*_daemon*" -and $_.ProcessId -ne $PID } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}
# Is another Hermes process running that is NOT the tray's own child / the gateway? (desktop Hermes.exe, hermes CLI…)
function Test-OtherHermes {
    $script:found = $false
    Get-CimInstance Win32_Process -Filter "Name='Hermes.exe' OR Name='hermes.exe' OR Name='python.exe' OR Name='pythonw.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -and $_.CommandLine -match 'hermes' } |
        ForEach-Object {
            $c = [string]$_.CommandLine
            if ($c -match 'hermes-phone-relay\.py' -or $c -match 'gateway (run|tickets|ensure|attach|status|stop|list|restart|start)' -or
                $c -match 'hermes-tray\.ps1' -or $c -match 'tailscale-connect' -or $c -match 'hermes-vdisplay' -or
                $c -match 'live_sessions' -or $c -match 'hermes-elevate') { return }
            $script:found = $true
        }
    return $script:found
}
function Get-GatewayProcs {
    Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -like "*gateway run*" }
}
# Graceful first: 'gateway stop' drains the gateway, then wait up to 20 s for it to exit. Only a gateway still
# alive after that is force-killed, and that is logged: a forced kill is recorded as UNCLEAN by the ledger.
function Stop-Gateway {
    try {
        $p = Start-Process $Hermes -ArgumentList "gateway", "stop", "--all", "-y" -WindowStyle Hidden -PassThru
        if (-not $p.WaitForExit(60000)) { Write-GwLog "gateway stop did not return within 60 s" }
        else { Write-GwLog "gateway stop exited with code $($p.ExitCode)" }
    } catch { Write-GwLog "gateway stop could not be started: $($_.Exception.Message)" }
    $deadline = (Get-Date).AddSeconds(20)
    while (@(Get-GatewayProcs).Count -gt 0 -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 500 }
    $left = @(Get-GatewayProcs)
    if ($left.Count -gt 0) {
        Write-GwLog ("gateway still running 20 s after stop; force-killing pid(s) " + (($left | ForEach-Object { $_.ProcessId }) -join ", "))
        $left | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    }
}
# Exit: stop our own children; only stop the gateway when nothing else Hermes is left running.
function Exit-Tray {
    Stop-Relay
    Stop-VdisplayHost
    if (-not (Test-OtherHermes)) { Stop-Gateway }
    $tray.Visible = $false
    [System.Windows.Forms.Application]::Exit()
}

# ---- taskbar auto-hide repair: adding/removing the virtual monitor can leave Explorer believing auto-hide is off
# (the setting in StuckRects3 still says on, the taskbar stays visible). Re-assert it when the two disagree twice in a row.
Add-Type -TypeDefinition @"
using System; using System.Runtime.InteropServices;
public class HermesAppBar {
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int l, t, r, b; }
  [StructLayout(LayoutKind.Sequential)] public struct APPBARDATA { public int cb; public IntPtr hwnd; public uint msg; public uint edge; public RECT rc; public IntPtr lp; }
  [DllImport("shell32.dll")] static extern UIntPtr SHAppBarMessage(uint m, ref APPBARDATA d);
  [DllImport("user32.dll")] static extern IntPtr FindWindow(string c, string n);
  public static int State() { var d = new APPBARDATA(); d.cb = Marshal.SizeOf(d); return (int)SHAppBarMessage(4, ref d); }
  public static void SetAutoHide() { var d = new APPBARDATA(); d.cb = Marshal.SizeOf(d); d.hwnd = FindWindow("Shell_TrayWnd", null); d.lp = (IntPtr)1; SHAppBarMessage(10, ref d); }
}
"@ -ErrorAction SilentlyContinue
$script:tbBad = 0
# Never act while the vdisplay daemon is changing monitors / screen state (state.json busy flag, or timing.log written
# in the last 15 s): a SetAutoHide then can raise "A toolbar is already hidden on this side of your screen".
function Test-VdisplayBusy {
    try {
        $d = Join-Path $env:LOCALAPPDATA "hermes\vdisplay"
        $f = Join-Path $d "state.json"
        if (Test-Path $f) {
            $st = Get-Content $f -Raw | ConvertFrom-Json
            $age = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds() - [double]$st.t
            if ($st.busy -and $age -lt 180) { return $true }
        }
        $l = Join-Path $d "timing.log"
        if ((Test-Path $l) -and ((Get-Date) - (Get-Item $l).LastWriteTime).TotalSeconds -lt 15) { return $true }
    } catch {}
    return $false
}
function Repair-TaskbarAutoHide {
    try {
        if ([HermesAppBar]::State() -band 1) { $script:tbBad = 0; return }   # already auto-hide: nothing to repair
        if (Test-VdisplayBusy) { $script:tbBad = 0; return }
        $s = (Get-ItemProperty "HKCU:\Software\Microsoft\Windows\CurrentVersion\Explorer\StuckRects3" -ErrorAction Stop).Settings
        $wantHide = (($s[8] -band 1) -eq 1)
        if ($wantHide) {
            if (++$script:tbBad -ge 3 -and -not (Test-VdisplayBusy) -and -not ([HermesAppBar]::State() -band 1)) {
                [HermesAppBar]::SetAutoHide(); $script:tbBad = 0
            }
        } else { $script:tbBad = 0 }
    } catch {}
}
function Restart-Gateway {
    Stop-Gateway
    $script:gwTries = 0; $script:gwNext = [datetime]::MinValue; $script:gwFailToast = $false
    Start-GatewayEnsure "restart"
}
function Restart-Relay {
    Stop-Relay
    Start-Sleep -Milliseconds 800
    Start-Relay
}

# ---------------------------------------------------------------- UI
# ---- pairing (in this process: no extra console window, no extra taskbar entry) -----------------------------
# Relay calls are localhost-only on the relay (POST /pair/new, /pair/cancel, GET /pair/devices, POST /pair/devices/revoke, GET /gateway/check).
# Event handlers run in script scope, so anything they read is kept in $script: variables.
$script:pairForm = $null; $script:pairTip = $null; $script:devForm = $null; $script:devList = $null
function Relay-Api([string]$method, [string]$path, $body = $null) {
    $p = @{ Method = $method; Uri = "http://127.0.0.1:$Port$path"; TimeoutSec = 10 }
    if ($null -ne $body) { $p.Body = ($body | ConvertTo-Json -Compress); $p.ContentType = "application/json" }
    Invoke-RestMethod @p
}
function Set-ClipText([string]$text) {
    try { [System.Windows.Forms.Clipboard]::SetText($text); return $true } catch { return $false }
}
function Show-PairWindow {
    if ($script:pairForm -and -not $script:pairForm.IsDisposed) { $script:pairForm.Activate(); return }
    try { $j = Relay-Api "POST" "/pair/new" }
    catch { $toast.Show(4000, "Hermes relay", (T "Could not create a pairing code: the relay is not running." "无法创建配对码：中继未运行。"), "Warning"); return }
    if (-not $j.qr_png) {
        Relay-Api "POST" "/pair/cancel" @{ code = $j.code } | Out-Null
        $toast.Show(5000, "Hermes relay", (T "QR code unavailable: $($j.qr_error)" "二维码不可用：$($j.qr_error)"), "Warning"); return
    }
    $script:pairCode = [string]$j.code; $script:pairLink = [string]$j.link
    $script:pairEnd = [DateTime]::UtcNow.AddSeconds([int]$j.expires_in)
    $f = New-Object System.Windows.Forms.Form
    $f.Text = T "Hermes pairing" "Hermes 配对"
    $f.FormBorderStyle = "FixedDialog"; $f.MaximizeBox = $false; $f.MinimizeBox = $false
    $f.ShowInTaskbar = $false; $f.TopMost = $true; $f.StartPosition = "CenterScreen"
    $f.ClientSize = New-Object System.Drawing.Size(340, 430)
    try { $f.Icon = [System.Drawing.Icon]::FromHandle((Get-RelayBitmap 64).GetHicon()) } catch {}
    $bytes = [Convert]::FromBase64String([string]$j.qr_png)
    $ms = New-Object System.IO.MemoryStream(, $bytes)
    $img = [System.Drawing.Image]::FromStream($ms)
    $pb = New-Object System.Windows.Forms.PictureBox
    $pb.Image = $img; $pb.SizeMode = "Zoom"; $pb.Size = New-Object System.Drawing.Size(300, 300)
    $pb.Location = New-Object System.Drawing.Point(20, 12); $pb.Cursor = [System.Windows.Forms.Cursors]::Hand
    $script:pairPb = $pb
    $script:pairTip = New-Object System.Windows.Forms.ToolTip
    $script:pairTip.SetToolTip($pb, (T "Click to copy the pairing link" "点击复制配对链接"))
    $lblCode = New-Object System.Windows.Forms.Label
    $lblCode.Text = $script:pairCode; $lblCode.Font = New-Object System.Drawing.Font("Consolas", 18, [System.Drawing.FontStyle]::Bold)
    $lblCode.AutoSize = $false; $lblCode.TextAlign = "MiddleCenter"
    $lblCode.Size = New-Object System.Drawing.Size(300, 36); $lblCode.Location = New-Object System.Drawing.Point(20, 318)
    $lblTime = New-Object System.Windows.Forms.Label
    $lblTime.AutoSize = $false; $lblTime.TextAlign = "MiddleCenter"
    $lblTime.Size = New-Object System.Drawing.Size(300, 22); $lblTime.Location = New-Object System.Drawing.Point(20, 358)
    $script:pairLblTime = $lblTime
    $lblHint = New-Object System.Windows.Forms.Label
    $lblHint.Text = T "Scan with the Hermes app. One use, expires in 5 minutes. Click the QR code to copy the link." "用 Hermes 应用扫描。仅可使用一次，5 分钟后失效。点击二维码可复制链接。"
    $lblHint.AutoSize = $false; $lblHint.TextAlign = "TopCenter"
    $lblHint.Size = New-Object System.Drawing.Size(300, 40); $lblHint.Location = New-Object System.Drawing.Point(20, 384)
    $f.Controls.AddRange(@($pb, $lblCode, $lblTime, $lblHint))
    $pb.add_Click({
        if (Set-ClipText $script:pairLink) { $toast.Show(2000, "Hermes relay", (T "Copied" "已复制"), "Info") }
        else { $toast.Show(3000, "Hermes relay", (T "Could not copy. The link is in the QR code." "复制失败，链接已在二维码中。"), "Warning") }
    })
    $script:pairTm = New-Object System.Windows.Forms.Timer; $script:pairTm.Interval = 1000
    $script:pairTm.add_Tick({
        $left = [int][Math]::Ceiling(($script:pairEnd - [DateTime]::UtcNow).TotalSeconds)
        if ($left -le 0) {
            $script:pairLblTime.Text = T "Expired. Open the window again for a new code." "已过期，请重新打开窗口获取新码。"
            $script:pairPb.Enabled = $false; $script:pairTm.Stop()
        } else {
            $script:pairLblTime.Text = (T "Expires in" "剩余") + " " + ("{0}:{1:00}" -f [int][Math]::Floor($left / 60), ($left % 60))
        }
    })
    $script:pairTm.Start()
    $f.add_FormClosed({
        $script:pairTm.Stop(); $script:pairTm.Dispose()
        try { Relay-Api "POST" "/pair/cancel" @{ code = $script:pairCode } | Out-Null } catch {}
        $script:pairForm = $null
    })
    $script:pairForm = $f
    $f.Show()
}
function Refresh-DeviceList {
    $lv = $script:devList
    if (-not $lv) { return }
    $lv.Items.Clear()
    try { $r = Relay-Api "GET" "/pair/devices" } catch { return }
    foreach ($d in @($r.devices)) {
        $it = New-Object System.Windows.Forms.ListViewItem([string]$d.name)
        [void]$it.SubItems.Add([string]$d.platform); [void]$it.SubItems.Add([string]$d.paired_at); [void]$it.SubItems.Add([string]$d.last_seen)
        $it.Tag = [string]$d.id
        [void]$lv.Items.Add($it)
    }
}
function Show-PairedDevices {
    if ($script:devForm -and -not $script:devForm.IsDisposed) { $script:devForm.Activate(); Refresh-DeviceList; return }
    $f = New-Object System.Windows.Forms.Form
    $f.Text = T "Paired devices" "已配对设备"
    $f.FormBorderStyle = "FixedDialog"; $f.MaximizeBox = $false; $f.MinimizeBox = $false
    $f.ShowInTaskbar = $false; $f.TopMost = $true; $f.StartPosition = "CenterScreen"
    $f.ClientSize = New-Object System.Drawing.Size(560, 320)
    $lv = New-Object System.Windows.Forms.ListView
    $lv.View = "Details"; $lv.FullRowSelect = $true; $lv.MultiSelect = $false; $lv.HideSelection = $false
    $lv.Location = New-Object System.Drawing.Point(12, 12); $lv.Size = New-Object System.Drawing.Size(536, 250)
    [void]$lv.Columns.Add((T "Name" "名称"), 180); [void]$lv.Columns.Add((T "Platform" "平台"), 80)
    [void]$lv.Columns.Add((T "Paired (UTC)" "配对时间 (UTC)"), 140); [void]$lv.Columns.Add((T "Last seen (UTC)" "最后在线 (UTC)"), 120)
    $btnRefresh = New-Object System.Windows.Forms.Button
    $btnRefresh.Text = T "Refresh" "刷新"; $btnRefresh.Location = New-Object System.Drawing.Point(12, 275); $btnRefresh.Size = New-Object System.Drawing.Size(100, 30)
    $btnRevoke = New-Object System.Windows.Forms.Button
    $btnRevoke.Text = T "Revoke" "撤销"; $btnRevoke.Location = New-Object System.Drawing.Point(448, 275); $btnRevoke.Size = New-Object System.Drawing.Size(100, 30)
    $script:devList = $lv; $script:devForm = $f
    $f.Controls.AddRange(@($lv, $btnRefresh, $btnRevoke))
    $btnRefresh.add_Click({ Refresh-DeviceList })
    $btnRevoke.add_Click({
        $sel = $script:devList.SelectedItems
        if ($sel.Count -eq 0) { return }
        $id = [string]$sel[0].Tag; $name = [string]$sel[0].Text
        $ans = [System.Windows.Forms.MessageBox]::Show((T "Revoke '$name'? It will be disconnected and must pair again." "撤销“$name”？它将被断开，需要重新配对。"), "Hermes relay", "YesNo", "Question")
        if ($ans -ne [System.Windows.Forms.DialogResult]::Yes) { return }
        try {
            Relay-Api "POST" "/pair/devices/revoke" @{ id = $id } | Out-Null
            $toast.Show(3000, "Hermes relay", (T "Device revoked" "设备已撤销"), "Info")
        } catch { $toast.Show(4000, "Hermes relay", (T "Could not revoke: the relay is not running." "撤销失败：中继未运行。"), "Warning") }
        Refresh-DeviceList
    })
    $f.add_FormClosed({ $script:devForm = $null; $script:devList = $null })
    Refresh-DeviceList
    $f.Show()
}

$tray = New-Object System.Windows.Forms.NotifyIcon
# Notifications are real Windows toasts under our own app id, so the top-left icon is the current Hermes icon
# (hermes-tray.png), not the host process / a cached old tray icon. Falls back to the classic balloon on any error.
$ToastId = "HermesAndroid.Tray"
$ToastPng = Join-Path $Launch "hermes-tray.png"
try {
    # Name the png after the .ico content so a changed icon is a new IconUri (Windows caches toast icons by path).
    $icoHash = if (Test-Path $RelayIco) { (Get-FileHash $RelayIco -Algorithm MD5).Hash.Substring(0, 8) } else { "base" }
    Get-ChildItem $Launch -Filter "hermes-tray-*.png" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    $ToastPng = Join-Path $Launch "hermes-tray-$icoHash.png"
    $b = Get-RelayBitmap 128; $b.Save($ToastPng, [System.Drawing.Imaging.ImageFormat]::Png); $b.Dispose()
    $rk = "HKCU:\Software\Classes\AppUserModelId\$ToastId"
    if (-not (Test-Path $rk)) { New-Item -Path $rk -Force | Out-Null }
    Set-ItemProperty -Path $rk -Name DisplayName -Value "Hermes relay"
    Set-ItemProperty -Path $rk -Name IconUri -Value $ToastPng
    Set-ItemProperty -Path $rk -Name IconBackgroundColor -Value "FF000000"
} catch {}
$toast = New-Object PSObject
$toast | Add-Member -MemberType ScriptMethod -Name Show -Value {
    param($ms, $title, $text, $kind)
    try {
        [void][Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime]
        [void][Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime]
        $x = New-Object Windows.Data.Xml.Dom.XmlDocument
        $e = { param($v) [System.Security.SecurityElement]::Escape([string]$v) }
        $x.LoadXml("<toast><visual><binding template=`"ToastGeneric`"><text>$(& $e $title)</text><text>$(& $e $text)</text></binding></visual></toast>")
        $n = New-Object Windows.UI.Notifications.ToastNotification $x
        $n.ExpirationTime = [DateTimeOffset]::Now.AddMilliseconds([Math]::Max(3000, [int]$ms))
        [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($ToastId).Show($n)
    } catch { try { $tray.ShowBalloonTip($ms, $title, $text, $kind) } catch {} }
}
$tray.Icon = $Icons.warn; $tray.Text = "Hermes relay"; $tray.Visible = $true
$menu = New-Object System.Windows.Forms.ContextMenuStrip
$miRelay = $menu.Items.Add("…"); $miGw = $menu.Items.Add("…")
$PcVer = try { (Get-Content (Join-Path $Launch "pc-version.txt") -Raw -ErrorAction Stop).Trim() } catch { "" }
$miVer = $menu.Items.Add("Hermes relay " + $(if ($PcVer) { $PcVer } else { "(" + (T "version unknown" "版本未知") + ")" }))
foreach ($m in $miRelay, $miGw, $miVer) { $m.Enabled = $false }
$miCl = New-Object System.Windows.Forms.ToolStripMenuItem "…"; [void]$menu.Items.Add($miCl)
[void]$menu.Items.Add((New-Object System.Windows.Forms.ToolStripSeparator))
$menu.Items.Add((T "Restart relay" "重启中继")).add_Click({ Restart-Relay; $toast.Show(3000, "Hermes relay", (T "Restarting the relay…" "正在重启中继…"), "Info") })
$menu.Items.Add((T "Restart gateway" "重启 Gateway")).add_Click({
    $toast.Show(3000, "Hermes relay", (T "Restarting the gateway…" "正在重启 Gateway…"), "Info")
    Restart-Gateway; $script:lastGw = Get-Date; $script:next = 8
})
$menu.Items.Add((T "Open log" "打开日志")).add_Click({ if (Test-Path $Log) { Start-Process notepad.exe $Log } })
$menu.Items.Add((T "Show pairing QR code" "显示配对二维码")).add_Click({ Show-PairWindow })
$menu.Items.Add((T "Paired devices" "已配对设备")).add_Click({ Show-PairedDevices })
$menu.Items.Add((T "Check for updates" "检查更新")).add_Click({
    $res = Join-Path $Launch "update-result.txt"
    Remove-Item $res -Force -ErrorAction SilentlyContinue
    $toast.Show(3000, "Hermes relay", (T "Checking for updates…" "正在检查更新…"), "Info")
    Start-Process powershell -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$(Join-Path $Launch 'update-pc.ps1')`"" -WindowStyle Hidden
    $script:updTimer = New-Object System.Windows.Forms.Timer; $script:updTimer.Interval = 1500; $script:updTries = 0
    $script:updTimer.add_Tick({
        $script:updTries++
        if (Test-Path $res) {
            $script:updTimer.Stop(); $r = (Get-Content $res -Raw).Trim()
            if ($r -like "updated*") { $toast.Show(10000, "Hermes relay", (T "Updated to $($r.Substring(8)). Restart the tray and the relay to apply." "已更新到 $($r.Substring(8))。请重启托盘和中继使其生效。"), "Info") }
            elseif ($r -like "uptodate*") { $toast.Show(4000, "Hermes relay", (T "Already up to date ($($r.Substring(9)))." "已是最新版（$($r.Substring(9))）。"), "Info") }
            else { $toast.Show(8000, "Hermes relay", (T "Update failed: " "更新失败：") + $r.Substring([Math]::Min(5, $r.Length)), "Warning") }
        } elseif ($script:updTries -gt 240) { $script:updTimer.Stop(); $toast.Show(5000, "Hermes relay", (T "Update timed out." "更新超时。"), "Warning") }
    })
    $script:updTimer.Start() })
$menu.Items.Add((T "Install desktop client" "安装桌面客户端")).add_Click({
    $res = Join-Path $Launch "install-desktop-result.txt"
    Remove-Item $res -Force -ErrorAction SilentlyContinue
    $toast.Show(4000, "Hermes relay", (T "Downloading the desktop client…" "正在下载桌面客户端…"), "Info")
    Start-Process powershell -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$(Join-Path $Launch 'install-desktop.ps1')`"" -WindowStyle Hidden
    $script:idTimer = New-Object System.Windows.Forms.Timer; $script:idTimer.Interval = 2000; $script:idTries = 0
    $script:idTimer.add_Tick({
        $script:idTries++
        if (Test-Path $res) {
            $script:idTimer.Stop(); $r = (Get-Content $res -Raw).Trim()
            if ($r -like "installed*") { $toast.Show(8000, "Hermes relay", (T "Desktop client $($r.Substring(10)) installed." "桌面客户端 $($r.Substring(10)) 已安装。"), "Info") }
            else { $toast.Show(8000, "Hermes relay", (T "Desktop install failed: " "桌面客户端安装失败：") + $r.Substring([Math]::Min(5, $r.Length)), "Warning") }
        } elseif ($script:idTries -gt 900) { $script:idTimer.Stop(); $toast.Show(5000, "Hermes relay", (T "Desktop install timed out." "桌面客户端安装超时。"), "Warning") }
    })
    $script:idTimer.Start() })
# ---- agent virtual screen (hermes-vdisplay.py; driver installed by install.ps1)
$VdPy  = Join-Path $env:LOCALAPPDATA "hermes\hermes-agent\venv\Scripts\python.exe"
function Vd([string[]]$a) {
    Start-Process $VdPy -ArgumentList (@("-I", "`"$VdCli`"") + $a) -WindowStyle Hidden }
$miVd = New-Object System.Windows.Forms.ToolStripMenuItem (T "Agent virtual screen" "Agent 虚拟屏")
foreach ($it in @(
        @((T "Agent screen on" "开启 Agent 屏"), @("on")),
        @((T "Agent screen off" "关闭 Agent 屏"), @("off")),
        @("-", $null),
        @((T "Screen off (windows to virtual screen)" "关闭屏幕（窗口挪到虚拟屏）"), @("screen", "off")),
        @((T "Screen on" "打开屏幕"), @("screen", "on")))) {
    if ($it[0] -eq "-") { [void]$miVd.DropDownItems.Add((New-Object System.Windows.Forms.ToolStripSeparator)); continue }
    $a = $it[1]; $mi = $miVd.DropDownItems.Add($it[0]); $mi.Tag = $a
    $mi.add_Click({ param($s) Vd $s.Tag }) }
$miVd.Visible = Test-Path $VdCli
[void]$menu.Items.Add($miVd)
$miAuto = New-Object System.Windows.Forms.ToolStripMenuItem (T "Start with Windows" "开机自启")
$miAuto.CheckOnClick = $true
$miAuto.Checked = [bool](Get-ScheduledTask -TaskName $Task -ErrorAction SilentlyContinue | Where-Object { $_.State -ne 'Disabled' })
$miAuto.add_Click({
    if ($miAuto.Checked) { Enable-ScheduledTask -TaskName $Task -ErrorAction SilentlyContinue }
    else { Disable-ScheduledTask -TaskName $Task -ErrorAction SilentlyContinue } })
[void]$menu.Items.Add($miAuto)
$miAutoTs = New-Object System.Windows.Forms.ToolStripMenuItem (T "Auto start Tailscale" "自动启动 Tailscale")
$miAutoTs.CheckOnClick = $true; $miAutoTs.Checked = $script:AutoTs
$miAutoTs.add_Click({ $script:AutoTs = $miAutoTs.Checked; Set-Setting "autoTailscale" $script:AutoTs })
[void]$menu.Items.Add($miAutoTs)
$miAutoHs = New-Object System.Windows.Forms.ToolStripMenuItem (T "Auto start Mobile hotspot" "自动启动移动热点")
$miAutoHs.CheckOnClick = $true; $miAutoHs.Checked = $script:AutoHotspot
$miAutoHs.add_Click({ $script:AutoHotspot = $miAutoHs.Checked; Set-Setting "autoHotspot" $script:AutoHotspot })
[void]$menu.Items.Add($miAutoHs)
[void]$menu.Items.Add((New-Object System.Windows.Forms.ToolStripSeparator))
$menu.Items.Add((T "Restart tray" "重启托盘")).add_Click({
    # stop our children (the new tray starts them again), keep the gateway, then relaunch through the elevated task
    Stop-Relay; Stop-VdisplayHost
    $tray.Visible = $false; $mutex.ReleaseMutex()
    $cmd = 'Start-Sleep 2; if (Get-ScheduledTask -TaskName HermesAndroidTray -EA SilentlyContinue) { Start-ScheduledTask -TaskName HermesAndroidTray } else { Start-Process wscript.exe -ArgumentList "//B","//Nologo","`\"' + $Vbs + '`\"" }'
    Start-Process powershell -ArgumentList "-NoProfile","-ExecutionPolicy","Bypass","-WindowStyle","Hidden","-Command",$cmd -WindowStyle Hidden
    [System.Windows.Forms.Application]::Exit()
})
$menu.Items.Add((T "Exit" "退出")).add_Click({ Exit-Tray })
$tray.ContextMenuStrip = $menu
$tray.add_MouseClick({ if ($_.Button -eq "Left") { $script:next = 0 } })   # left click: re-check now

$names = @{ relay = (T "Relay" "中继"); gw = "Hermes gateway"; ts = "Tailscale" }
$word  = @{ ok = (T "OK" "正常"); warn = (T "not connected" "未连接"); bad = (T "down" "异常") }
$mark  = @{ ok = "●"; warn = "◐"; bad = "○" }
$state = @{ relay = "ok"; gw = "ok"; ts = "ok" }; $fails = @{ relay = 0; gw = 0; ts = 0 }
$script:lastHs = [datetime]::MinValue; $script:hsProc = $null
$script:next = 0; $script:lastRelay = [datetime]::MinValue
$script:lastGw = [datetime]::MinValue; $script:lastTsFix = [datetime]::MinValue
$script:tsResSeen = if (Test-Path $TsRes) { (Get-Item $TsRes).LastWriteTime } else { [datetime]::MinValue }

function Tick {
    $now = @{ relay = (Check-Relay) }
    $now.gw = if ($now.relay -eq "ok") { Check-Gateway } else { "bad" }
    $now.ts = Check-Tailscale

    # Keep the relay running (the tray is the sole owner now): restart after 2 failed checks, at most once a minute.
    if ($now.relay -ne "ok" -and $fails.relay -ge 1 -and ((Get-Date) - $script:lastRelay).TotalSeconds -gt 60) {
        $script:lastRelay = Get-Date
        Start-Relay
    }
    # Gateway down (but the relay reachable): 'gateway ensure' with backoff until the health check confirms it.
    Update-GatewayRecovery $now.gw
    if ($now.gw -ne "ok" -and $now.relay -eq "ok" -and -not $script:gwEns -and (Get-Date) -ge $script:gwNext) {
        Start-GatewayEnsure "gateway down"
    }
    # Tailscale down: start it and connect (login page if needed); right away, then at most once a minute.
    if ($script:AutoTs -and $now.ts -ne "ok" -and (Test-Path $TsFix) -and ((Get-Date) - $script:lastTsFix).TotalSeconds -ge 60) {
        $script:lastTsFix = Get-Date
        Start-Tailscale
    }
    # vdisplay host: restart it if an agent screen is wanted but the host died.
    Ensure-VdisplayHost
    # Mobile hotspot: whenever it is off (user turned it off, sleep/resume, ...) switch it on again. -Watch is silent when it is already on.
    if ($script:AutoHotspot -and (Test-Path $HsPs) -and ((Get-Date) - $script:lastHs).TotalSeconds -ge 20 -and
        -not ($script:hsProc -and -not $script:hsProc.HasExited)) {
        $script:lastHs = Get-Date
        $script:hsProc = Start-Process "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", "`"$HsPs`"", "-Watch" -WindowStyle Hidden -PassThru
    }
    Repair-TaskbarAutoHide
    if ((Test-Path $HsRes) -and (Get-Item $HsRes).LastWriteTime -gt $script:hsSeen) {
        $script:hsSeen = (Get-Item $HsRes).LastWriteTime
        $r = (Get-Content $HsRes -Raw).Trim()
        if ($r -like "fail*") { $toast.Show(8000, "Hermes relay", (T "Mobile hotspot: " "移动热点：") + $r.Substring(5).Trim(), "Warning") }
        else { $toast.Show(4000, "Hermes relay", (T "Mobile hotspot is on" "移动热点已开启"), "Info") }
    }
    if ((Test-Path $TsRes) -and (Get-Item $TsRes).LastWriteTime -gt $script:tsResSeen) {
        $script:tsResSeen = (Get-Item $TsRes).LastWriteTime
        $r = (Get-Content $TsRes -Raw).Trim()
        if ($r -like "fail*") { $toast.Show(8000, "Hermes relay", (T "Tailscale reconnect: " "Tailscale 重连：") + $r.Substring(5).Trim(), "Warning") }
        else { $script:next = 2 }    # connected: refresh the menu soon
    }
    foreach ($k in "relay", "gw", "ts") {
        $fails[$k] = if ($now[$k] -eq "ok") { 0 } else { $fails[$k] + 1 }
        # Notify only after 2 consecutive bad checks (ignores blips), and once when it recovers.
        if ($fails[$k] -eq 2 -and $state[$k] -eq "ok") {
            $state[$k] = $now[$k]
            $toast.Show(5000, "Hermes relay", "$($names[$k]): $($word[$now[$k]])", "Warning")
        } elseif ($now[$k] -eq "ok" -and $state[$k] -ne "ok") {
            $state[$k] = "ok"
            $toast.Show(3000, "Hermes relay", "$($names[$k]): $($word.ok)", "Info")
        }
    }
    $miRelay.Text = "$($mark[$now.relay])  $($names.relay) :$Port  $($word[$now.relay])"
    $miGw.Text    = "$($mark[$now.gw])  $($names.gw)  $($word[$now.gw])"
    try {
        $cl = @((Invoke-RestMethod "http://127.0.0.1:$Port/_clients" -TimeoutSec 3).clients)
        $via = @{ tailscale = "Tailscale"; lan = "LAN"; hotspot = (T "Hotspot" "热点"); other = (T "Other" "其他") }
        $miCl.Text = (T "Clients: " "已连接客户端：") + $cl.Count
        $miCl.DropDownItems.Clear()
        foreach ($c in $cl) {
            $ua = [string]$c.ua; $who = if ($ua -match '^(\S+)') { $Matches[1] } else { "client" }
            $it = $miCl.DropDownItems.Add("$who  $($c.ip)  [$($via[[string]$c.via])]  $($c.age)s")
            $it.Enabled = $false
        }
        if ($cl.Count -eq 0) { $it = $miCl.DropDownItems.Add((T "(none in the last 3 min)" "（最近 3 分钟无）")); $it.Enabled = $false }
    } catch { $miCl.Text = (T "Clients: ?" "已连接客户端：?") }
    $worst = if ($now.relay -ne "ok" -or $now.gw -ne "ok") { "bad" } else { "ok" }   # Tailscale state is shown in the menu only
    $tray.Icon = $Icons[$worst]
    $t = "Hermes relay · " + $(if ($worst -eq "ok") { $word.ok } else { ($names.Keys | Where-Object { $_ -ne "ts" -and $now[$_] -ne "ok" } | ForEach-Object { $names[$_] }) -join ", " })
    $tray.Text = $t.Substring(0, [Math]::Min(63, $t.Length))
}

# ---- bring everything up once at start (relay, gateway, tailscale, vdisplay host) --------------
Start-Relay
Ensure-Gateway
Start-Tailscale
Ensure-VdisplayHost
# Mobile hotspot: hidden Windows PowerShell 5.1 child (WinRT), never on the UI thread; it retries and has its own time limit.
$script:hsSeen = if (Test-Path $HsRes) { (Get-Item $HsRes).LastWriteTime } else { [datetime]::MinValue }
if ($script:AutoHotspot -and (Test-Path $HsPs)) {
    Start-Process "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -ArgumentList "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", "`"$HsPs`"", "-Start" -WindowStyle Hidden | Out-Null
}

$timer = New-Object System.Windows.Forms.Timer; $timer.Interval = 1000
$timer.add_Tick({
    try { Watch-GatewayEnsure } catch {}
    $script:next--
    if ($script:next -le 0) { $script:next = 15; try { Tick } catch {} }
})
$timer.Start()
[System.Windows.Forms.Application]::Run()
$tray.Dispose(); $mutex.ReleaseMutex()
