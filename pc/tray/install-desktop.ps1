# Hermes relay tray: download the latest Hermes desktop client MSI and install it (the tray runs elevated).
# Writes one line to install-desktop-result.txt: "installed <tag>" | "fail <reason>".
$ErrorActionPreference = "Stop"
$Repo = "o12r/HermesDesktop"
$Launch = Join-Path (Join-Path $env:LOCALAPPDATA "hermes") "launchers"
$Res = Join-Path $Launch "install-desktop-result.txt"
function Done($s) { Set-Content -Path $Res -Value $s -Encoding UTF8; exit 0 }
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $rel = Invoke-RestMethod "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ "User-Agent" = "HermesAndroid" } -TimeoutSec 30
    $asset = $rel.assets | Where-Object { $_.name -like "Hermes-*.msi" } | Select-Object -First 1
    if (-not $asset) { Done "fail no MSI in release $($rel.tag_name)" }
    $tmp = Join-Path $env:TEMP ("hermes-desktop-" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force $tmp | Out-Null
    $msi = Join-Path $tmp $asset.name
    Invoke-WebRequest $asset.browser_download_url -OutFile $msi -UseBasicParsing -TimeoutSec 600
    $log = Join-Path $tmp "install.log"
    # the MSI stops a running older Hermes itself (StopRunningHermes custom action)
    $p = Start-Process msiexec.exe -ArgumentList "/i", "`"$msi`"", "/passive", "/norestart", "/l*v", "`"$log`"" -Wait -PassThru
    if ($p.ExitCode -eq 0 -or $p.ExitCode -eq 3010) { Done "installed $($rel.tag_name)" }
    Done "fail msiexec exit $($p.ExitCode) (log: $log)"
} catch { Done "fail $($_.Exception.Message)" }
