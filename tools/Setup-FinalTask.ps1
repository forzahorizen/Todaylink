#requires -Version 5.1
<#
FinalTask / TodayLink bootstrap + one-package installer helpers.

Modes:
  check         Check Node/JDK/Android SDK and report (no downloads).
  sdk           Download/install portable Node 22, JDK 17 and Android SDK 34.
  configure     Create server/.env with random secrets and admin credentials.
  build-server  npm ci + TypeScript build.
  build-android Build the Android APK (debug by default, -Release optional).
  start         Start the server and print LAN/admin URLs.
  stop          Stop a server started by this script.
  status        Show server/SDK status.
  all           sdk + configure + build-server + build-android + start.

Examples:
  powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode all
  powershell -ExecutionPolicy Bypass -File tools\Setup-FinalTask.ps1 -Mode check
  ... -Mode all -JdkDir D:\jdk17 -AndroidSdkDir D:\android-sdk -AmapKey ... -AmapWebKey ...

SDK downloads are cached in .runtime/sdk and .runtime/downloads.  Nothing in
.runtime, local.properties, keystore.properties, server/.env, node_modules or
build output is part of the AGPL source package.
#>
param(
    [ValidateSet('all', 'check', 'sdk', 'configure', 'build-server', 'build-android', 'start', 'stop', 'status')]
    [string]$Mode = 'all',
    [string]$NodeDir = '',
    [string]$JdkDir = '',
    [string]$AndroidSdkDir = '',
    [string]$AmapKey = '',
    [string]$AmapWebKey = '',
    [ValidateSet('auto', 'full', 'lite')]
    [string]$MapMode = 'auto',
    [int]$ServerPort = 8787,
    [switch]$Release,
    [switch]$InstallApk,
    [switch]$NoStart,
    [switch]$NonInteractive
)

$ErrorActionPreference = 'Stop'
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $ScriptDir
$ServerDir = Join-Path $Root 'server'
$AndroidDir = Join-Path $Root 'android-app'
$RuntimeDir = Join-Path $Root '.runtime'
$SdkDir = Join-Path $RuntimeDir 'sdk'
$DownloadDir = Join-Path $RuntimeDir 'downloads'
$LogDir = Join-Path $RuntimeDir 'logs'
$PidFile = Join-Path $RuntimeDir 'server.pid'

# Per-run caches.  Without these, every Ensure-* call rescans .runtime/sdk
# recursively and re-spawns java/node just to read their version, which adds
# many seconds to a single setup run.
$script:DiscoveryCache = @{}
$script:JavaMajorCache = @{}
$script:LanCache = ''
$script:NodeDistCache = $null
$script:JdkDistCache = $null

function Write-Step([string]$Message) {
    Write-Host ""
    Write-Host "== $Message ==" -ForegroundColor Cyan
}

function Ensure-Dir([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) {
        New-Item -ItemType Directory -Force -Path $Path | Out-Null
    }
}

function Get-Sha256([string]$Path) {
    (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Test-ZipArchive([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $false }
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
        $z = [System.IO.Compression.ZipFile]::OpenRead($Path)
        $z.Dispose()
        return $true
    } catch { return $false }
}

function Expand-ZipFast([string]$Zip, [string]$Dest) {
    Ensure-Dir $Dest
    # Windows 10 1803+ ships bsdtar, which unpacks large zips several times
    # faster than PowerShell's Expand-Archive.
    $sysTar = Join-Path $env:SystemRoot 'System32\tar.exe'
    if (Test-Path -LiteralPath $sysTar) {
        & $sysTar -xf $Zip -C $Dest 2>$null
        if ($LASTEXITCODE -eq 0) { return }
    }
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
        [System.IO.Compression.ZipFile]::ExtractToDirectory($Zip, $Dest)
        return
    } catch {}
    Expand-Archive -LiteralPath $Zip -DestinationPath $Dest -Force
}

function Get-NodeVersion([string]$Exe) {
    try {
        $v = (& $Exe -v 2>$null | Select-Object -First 1)
        return ([string]$v).Trim().TrimStart('v')
    } catch { return '' }
}

function Get-JavaMajor([string]$Jdk) {
    $key = ($Jdk -replace '/', '\').TrimEnd('\').ToLowerInvariant()
    if ($script:JavaMajorCache.ContainsKey($key)) { return $script:JavaMajorCache[$key] }
    $oldPref = $ErrorActionPreference
    $major = 0
    try {
        $ErrorActionPreference = 'Continue'
        $exe = Join-Path $Jdk 'bin\java.exe'
        if (Test-Path -LiteralPath $exe) {
            $lines = & $exe -version 2>&1
            $text = ($lines | Out-String)
            $m = [regex]::Match($text, 'version\s+"(\d+)')
            if ($m.Success) { $major = [int]$m.Groups[1].Value }
        }
    } catch { $major = 0 }
    finally { $ErrorActionPreference = $oldPref }
    $script:JavaMajorCache[$key] = $major
    return $major
}

function Get-MajorFromVersion([string]$Version) {
    if (-not $Version) { return 0 }
    $m = [regex]::Match($Version, '^(\d+)')
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return 0
}

function Find-Node22 {
    if ($script:DiscoveryCache.ContainsKey('node')) { return $script:DiscoveryCache['node'] }
    $candidates = @()
    if ($NodeDir) { $candidates += $NodeDir }
    if ($env:FINAL_TASK_NODE_DIR) { $candidates += $env:FINAL_TASK_NODE_DIR }
    $cmd = Get-Command node.exe -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command node -ErrorAction SilentlyContinue }
    if ($cmd) { $candidates += (Split-Path -Parent $cmd.Source) }
    # Portable layout created by Install-Node22: .runtime/sdk/node/node-v22.x-win-x64
    $portableRoot = Join-Path $SdkDir 'node'
    if (Test-Path -LiteralPath $portableRoot) {
        $candidates += $portableRoot
        foreach ($d in @(Get-ChildItem -LiteralPath $portableRoot -Directory -ErrorAction SilentlyContinue)) {
            $candidates += $d.FullName
        }
        if (-not ($candidates | Where-Object { Test-Path -LiteralPath (Join-Path $_ 'node.exe') })) {
            Get-ChildItem -LiteralPath $portableRoot -Recurse -Directory -Filter 'node-v22*' -ErrorAction SilentlyContinue |
                ForEach-Object { $candidates += $_.FullName }
        }
    }
    $result = $null
    foreach ($dir in ($candidates | Select-Object -Unique)) {
        if (-not $dir) { continue }
        $exe = Join-Path $dir 'node.exe'
        if (-not (Test-Path -LiteralPath $exe)) { continue }
        $version = Get-NodeVersion $exe
        $major = Get-MajorFromVersion $version
        if ($major -eq 22 -or $major -eq 20) {
            $result = [pscustomobject]@{ Dir = $dir; Exe = $exe; Version = $version; Major = $major }
            break
        }
    }
    $script:DiscoveryCache['node'] = $result
    return $result
}

function Find-Jdk17 {
    if ($script:DiscoveryCache.ContainsKey('jdk')) { return $script:DiscoveryCache['jdk'] }
    $candidates = @()
    if ($JdkDir) { $candidates += $JdkDir }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $java = Get-Command java.exe -ErrorAction SilentlyContinue
    if (-not $java) { $java = Get-Command java -ErrorAction SilentlyContinue }
    if ($java) { $candidates += (Split-Path -Parent (Split-Path -Parent $java.Source)) }
    # Portable layout created by Install-Jdk17: .runtime/sdk/jdk17/jdk-17.x
    $portableRoot = Join-Path $SdkDir 'jdk17'
    if (Test-Path -LiteralPath $portableRoot) {
        $candidates += $portableRoot
        foreach ($d in @(Get-ChildItem -LiteralPath $portableRoot -Directory -ErrorAction SilentlyContinue)) {
            $candidates += $d.FullName
        }
        if (-not ($candidates | Where-Object { Test-Path -LiteralPath (Join-Path $_ 'bin\java.exe') })) {
            Get-ChildItem -LiteralPath $portableRoot -Recurse -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
                ForEach-Object { $candidates += $_.FullName }
        }
    }
    $result = $null
    foreach ($dir in ($candidates | Select-Object -Unique)) {
        if (-not $dir) { continue }
        if (-not (Test-Path -LiteralPath (Join-Path $dir 'bin\java.exe'))) { continue }
        $major = Get-JavaMajor $dir
        if ($major -ge 17 -and $major -le 21) {
            $result = [pscustomobject]@{ Dir = $dir; Exe = (Join-Path $dir 'bin\java.exe'); Major = $major }
            break
        }
    }
    $script:DiscoveryCache['jdk'] = $result
    return $result
}

function Test-AndroidSdk([string]$Dir) {
    if (-not $Dir) { return $false }
    return (Test-Path -LiteralPath (Join-Path $Dir 'platforms\android-34\android.jar')) -and
           (Test-Path -LiteralPath (Join-Path $Dir 'build-tools\34.0.0')) -and
           (Test-Path -LiteralPath (Join-Path $Dir 'platform-tools\adb.exe'))
}

function Find-AndroidSdk {
    if ($script:DiscoveryCache.ContainsKey('android')) { return $script:DiscoveryCache['android'] }
    $candidates = @()
    if ($AndroidSdkDir) { $candidates += $AndroidSdkDir }
    if ($env:ANDROID_SDK_ROOT) { $candidates += $env:ANDROID_SDK_ROOT }
    if ($env:ANDROID_HOME) { $candidates += $env:ANDROID_HOME }
    if ($env:LOCALAPPDATA) { $candidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk') }
    $candidates += (Join-Path $SdkDir 'android-sdk')
    if (Test-Path -LiteralPath $SdkDir) {
        Get-ChildItem -LiteralPath $SdkDir -Directory -Filter 'android-sdk*' -ErrorAction SilentlyContinue |
            ForEach-Object { $candidates += $_.FullName }
    }
    $result = ''
    foreach ($dir in ($candidates | Select-Object -Unique)) {
        if (Test-AndroidSdk $dir) { $result = $dir; break }
    }
    $script:DiscoveryCache['android'] = $result
    return $result
}

function Invoke-CurlDownload([string]$Url, [string]$Dest) {
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if (-not $curl) { return $false }
    # Windows 10 1803+ ships curl.exe.  Release downloads from GitHub/Adoptium
    # are often reset mid-stream on some networks; -C - resumes a partial file
    # and the loop retries a few times before giving up.
    for ($i = 1; $i -le 4; $i++) {
        Write-Host "  curl attempt $i/4"
        # Abort a stalled transfer after 30s below 20 KB/s so the caller can
        # fall back to the next mirror instead of waiting for --max-time.
        & $curl.Source -L --fail --silent --show-error --connect-timeout 20 --max-time 1800 `
            --speed-limit 20480 --speed-time 30 -C - -o $Dest $Url
        if ($LASTEXITCODE -eq 0) { return $true }
        if ($LASTEXITCODE -eq 33 -or $LASTEXITCODE -eq 416) {
            # Server does not support resume or the range is already complete.
            Remove-Item -LiteralPath $Dest -Force -ErrorAction SilentlyContinue
        }
        Start-Sleep -Seconds (2 * $i)
    }
    return $false
}

function Invoke-WebFile([string]$Url, [string]$Dest) {
    Ensure-Dir (Split-Path -Parent $Dest)
    $lastError = $null
    if (Invoke-CurlDownload $Url $Dest) { return }
    try {
        Invoke-WebRequest -Uri $Url -OutFile $Dest -UseBasicParsing -TimeoutSec 600
        return
    } catch {
        $lastError = $_
    }
    # Some Windows hosts fail WinHTTP/TLS to nodejs/adoptium.  Python is a
    # common fallback; the download still goes straight to the official URL.
    $py = Get-Command python.exe -ErrorAction SilentlyContinue
    if (-not $py) { $py = Get-Command python -ErrorAction SilentlyContinue }
    if ($py) {
        $pyCode = "import sys,urllib.request; d=urllib.request.urlopen(sys.argv[1],timeout=600).read(); open(sys.argv[2],'wb').write(d)"
        & $py.Source -c $pyCode $Url $Dest
        if ($LASTEXITCODE -eq 0) { return }
    }
    if ($lastError) { throw $lastError }
    throw "download failed: $Url"
}

function Invoke-WebText([string]$Url) {
    # curl avoids the slow proxy auto-detection of Windows PowerShell 5.1's
    # Invoke-WebRequest, which can add seconds to every metadata request.
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curl) {
        Ensure-Dir $DownloadDir
        $tmp = Join-Path $DownloadDir ('web-' + [Guid]::NewGuid().ToString('N') + '.txt')
        try {
            & $curl.Source -L --fail --silent --show-error --connect-timeout 10 --max-time 45 -o $tmp $Url
            if ($LASTEXITCODE -eq 0 -and (Test-Path -LiteralPath $tmp)) {
                $text = [System.IO.File]::ReadAllText($tmp)
                if ($text) { return $text }
            }
        } catch {} finally {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        }
    }
    try {
        return (Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 60).Content
    } catch {
        $tmp = Join-Path $DownloadDir ('web-' + [Guid]::NewGuid().ToString('N') + '.txt')
        try {
            Invoke-WebFile $Url $tmp
            return (Get-Content -LiteralPath $tmp -Raw)
        } finally {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        }
    }
}

function Get-WebJson([string]$Url) {
    return ((Invoke-WebText $Url) | ConvertFrom-Json)
}

function Invoke-Download([string]$Url, [string]$Dest, [string]$ExpectedSha256 = '') {
    Ensure-Dir (Split-Path -Parent $Dest)
    if (Test-Path -LiteralPath $Dest) {
        if ($ExpectedSha256) {
            if ((Get-Sha256 $Dest) -ne $ExpectedSha256.ToLowerInvariant()) {
                Remove-Item -LiteralPath $Dest -Force
            }
        } elseif ($Dest -match '\.zip$' -and -not (Test-ZipArchive $Dest)) {
            # A truncated zip left by an interrupted run would otherwise be
            # treated as a cache hit and fail during extraction.
            Remove-Item -LiteralPath $Dest -Force
        }
    }
    if (-not (Test-Path -LiteralPath $Dest)) {
        Write-Host "  download $Url"
        Invoke-WebFile $Url $Dest
    }
    if ($ExpectedSha256) {
        $actual = Get-Sha256 $Dest
        if ($actual -ne $ExpectedSha256.ToLowerInvariant()) {
            Remove-Item -LiteralPath $Dest -Force
            throw "checksum mismatch for $Url (expected $ExpectedSha256, got $actual)"
        }
    }
    return $Dest
}

function Get-NodeDistInfo {
    if ($script:NodeDistCache) { return $script:NodeDistCache }
    $sumsUrls = @(
        'https://cdn.npmmirror.com/binaries/node/latest-v22.x/SHASUMS256.txt',
        'https://nodejs.org/dist/latest-v22.x/SHASUMS256.txt'
    )
    $sums = $null
    foreach ($u in $sumsUrls) {
        try {
            $candidate = Invoke-WebText $u
            if ($candidate -match 'node-v22\.[0-9.]+-win-x64\.zip') { $sums = $candidate; break }
        } catch {}
    }
    if (-not $sums) { throw 'cannot fetch Node 22 SHASUMS256.txt from nodejs.org or npmmirror' }
    $line = ($sums -split "`n" | Where-Object { $_ -match 'node-v22\.[0-9.]+-win-x64\.zip$' } | Select-Object -First 1)
    if (-not $line) { throw 'cannot find Node 22 win-x64 zip in SHASUMS256.txt' }
    $parts = ($line.Trim() -split '\s+')
    $hash = $parts[0]
    $name = $parts[1]
    $version = ($name -replace '^node-v', '' -replace '-win-x64\.zip$', '')
    $official = "https://nodejs.org/dist/v$version/$name"
    $mirror = "https://cdn.npmmirror.com/binaries/node/v$version/$name"
    $script:NodeDistCache = [pscustomobject]@{
        Name = $name; Version = $version; Sha256 = $hash
        Urls = @($mirror, $official)
    }
    return $script:NodeDistCache
}

function Get-JdkDistInfo {
    if ($script:JdkDistCache) { return $script:JdkDistCache }
    $api = 'https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse'
    $assets = $null
    try {
        $assets = Get-WebJson $api
    } catch {
        Write-Host "  adoptium API unavailable: $($_.Exception.Message)" -ForegroundColor Yellow
    }
    $asset = if ($assets) { @($assets | Where-Object { $_.binary.package.link }) | Select-Object -First 1 } else { $null }
    if (-not $asset) { throw 'cannot find a Temurin 17 package' }
    $pkg = $asset.binary.package
    $name = $pkg.name
    # TUNA first: GitHub release downloads are frequently reset/blocked on
    # mainland-China networks.  The SHA-256 from the Adoptium API is checked
    # either way, so the mirror cannot substitute a different file.
    $script:JdkDistCache = [pscustomobject]@{
        Name = $name; Sha256 = $pkg.checksum
        Urls = @(
            "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/windows/$name",
            $pkg.link
        )
    }
    return $script:JdkDistCache
}

function Install-Node22 {
    Write-Step 'Node.js 22 portable'
    $dist = Get-NodeDistInfo
    $zip = Join-Path $DownloadDir $dist.Name
    $downloaded = $false
    foreach ($url in $dist.Urls) {
        try {
            Invoke-Download $url $zip $dist.Sha256 | Out-Null
            $downloaded = $true
            break
        } catch {
            Write-Host "  Node download failed from $url : $($_.Exception.Message)" -ForegroundColor Yellow
        }
    }
    if (-not $downloaded) { throw 'cannot download Node 22 from the official site or npmmirror' }
    $dest = Join-Path $SdkDir 'node'
    if (Test-Path -LiteralPath $dest) { Remove-Item -LiteralPath $dest -Recurse -Force }
    Ensure-Dir $dest
    Expand-ZipFast $zip $dest
    $exeFile = $null
    $firstDir = Get-ChildItem -LiteralPath $dest -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($firstDir -and (Test-Path -LiteralPath (Join-Path $firstDir.FullName 'node.exe'))) {
        $exeFile = Get-Item -LiteralPath (Join-Path $firstDir.FullName 'node.exe')
    } else {
        $exeFile = Get-ChildItem -LiteralPath $dest -Recurse -Filter node.exe -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if (-not $exeFile) { throw 'node.exe not found after extracting Node' }
    $dir = Split-Path -Parent $exeFile.FullName
    $script:DiscoveryCache.Remove('node')
    return [pscustomobject]@{ Dir = $dir; Exe = $exeFile.FullName; Version = (Get-NodeVersion $exeFile.FullName); Major = 22 }
}

function Install-Jdk17 {
    Write-Step 'Eclipse Temurin JDK 17 portable'
    $dist = Get-JdkDistInfo
    $zip = Join-Path $DownloadDir $dist.Name
    $downloaded = $false
    foreach ($url in $dist.Urls) {
        try {
            Invoke-Download $url $zip $dist.Sha256 | Out-Null
            $downloaded = $true
            break
        } catch {
            Write-Host "  JDK download failed from $url : $($_.Exception.Message)" -ForegroundColor Yellow
        }
    }
    if (-not $downloaded) { throw 'cannot download the Temurin 17 package from the official URL or mirrors' }
    $dest = Join-Path $SdkDir 'jdk17'
    if (Test-Path -LiteralPath $dest) { Remove-Item -LiteralPath $dest -Recurse -Force }
    Ensure-Dir $dest
    Expand-ZipFast $zip $dest
    $javaFile = $null
    $firstDir = Get-ChildItem -LiteralPath $dest -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($firstDir -and (Test-Path -LiteralPath (Join-Path $firstDir.FullName 'bin\java.exe'))) {
        $javaFile = Get-Item -LiteralPath (Join-Path $firstDir.FullName 'bin\java.exe')
    } else {
        $javaFile = Get-ChildItem -LiteralPath $dest -Recurse -Filter java.exe -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if (-not $javaFile) { throw 'java.exe not found after extracting JDK' }
    $jdk = Split-Path -Parent (Split-Path -Parent $javaFile.FullName)
    $script:DiscoveryCache.Remove('jdk')
    return [pscustomobject]@{ Dir = $jdk; Exe = $javaFile.FullName; Major = 17 }
}

function Install-AndroidSdk {
    Write-Step 'Android SDK command-line tools + API 34'
    $sdk = if ($AndroidSdkDir) { $AndroidSdkDir } else { Join-Path $SdkDir 'android-sdk' }
    Ensure-Dir $sdk
    $latest = Join-Path $sdk 'cmdline-tools\latest'
    $sdkManager = Join-Path $latest 'bin\sdkmanager.bat'
    if (-not (Test-Path -LiteralPath $sdkManager)) {
        $url = 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip'
        $zip = Join-Path $DownloadDir 'commandlinetools-win.zip'
        Invoke-Download $url $zip | Out-Null
        $tmp = Join-Path $DownloadDir 'cmdline-tools'
        if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Recurse -Force }
        Ensure-Dir $tmp
        Expand-ZipFast $zip $tmp
        $src = Get-ChildItem -LiteralPath $tmp -Recurse -Filter sdkmanager.bat | Select-Object -First 1
        if (-not $src) { throw 'sdkmanager.bat not found after extracting command-line tools' }
        $toolsRoot = Split-Path -Parent (Split-Path -Parent $src.FullName)
        # Both paths live under .runtime, so a move is instant; copying ~1000
        # extracted files was a noticeable part of the old setup time.
        if (Test-Path -LiteralPath $latest) { Remove-Item -LiteralPath $latest -Recurse -Force }
        Ensure-Dir (Split-Path -Parent $latest)
        try {
            Move-Item -LiteralPath $toolsRoot -Destination $latest -ErrorAction Stop
        } catch {
            Ensure-Dir $latest
            Copy-Item -Path (Join-Path $toolsRoot '*') -Destination $latest -Recurse -Force
        }
        $sdkManager = Join-Path $latest 'bin\sdkmanager.bat'
    }
    $jdk = Find-Jdk17
    if (-not $jdk) { throw 'JDK 17 is required before Android SDK setup' }
    $env:JAVA_HOME = $jdk.Dir
    $env:ANDROID_SDK_ROOT = $sdk
    $env:ANDROID_HOME = $sdk
    Ensure-Dir $LogDir
    $yes = Join-Path $RuntimeDir 'sdk-yes.txt'
    Set-Content -LiteralPath $yes -Value (('y' + "`r`n") * 100) -Encoding ASCII
    $cmd = '"' + $sdkManager + '" --sdk_root="' + $sdk + '" --licenses'
    $p = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', $cmd) -NoNewWindow -Wait -PassThru `
        -RedirectStandardInput $yes -RedirectStandardOutput (Join-Path $LogDir 'sdk-licenses.log') -RedirectStandardError (Join-Path $LogDir 'sdk-licenses.err')
    if ($p.ExitCode -ne 0) { Write-Host "  sdkmanager --licenses exit=$($p.ExitCode) (see $LogDir)" -ForegroundColor Yellow }

    # Only fetch missing packages, and fetch them concurrently: sdkmanager
    # downloads one package at a time, so three separate invocations cut the
    # wall time to roughly the slowest single download.  If any of them fails
    # (or prompts unexpectedly), fall back to one sequential invocation.
    $missing = @()
    if (-not (Test-Path -LiteralPath (Join-Path $sdk 'platform-tools\adb.exe'))) { $missing += 'platform-tools' }
    if (-not (Test-Path -LiteralPath (Join-Path $sdk 'platforms\android-34\android.jar'))) { $missing += 'platforms;android-34' }
    if (-not (Test-Path -LiteralPath (Join-Path $sdk 'build-tools\34.0.0'))) { $missing += 'build-tools;34.0.0' }
    $licenseOk = Test-Path -LiteralPath (Join-Path $sdk 'licenses\android-sdk-license')
    if ($missing.Count -gt 0 -and $licenseOk) {
        Write-Host "  installing: $($missing -join ', ')"
        $jobs = @()
        foreach ($pkg in $missing) {
            $jobs += Start-Job -ArgumentList @($sdkManager, $sdk, $pkg) -ScriptBlock {
                param($sm, $root, $p)
                & $sm "--sdk_root=$root" $p 2>&1 | Out-String
            }
        }
        try {
            $jobs | Wait-Job -Timeout 1200 | Out-Null
            $jobs | Receive-Job -ErrorAction SilentlyContinue | Out-Null
        } finally {
            $jobs | Remove-Job -Force -ErrorAction SilentlyContinue
        }
    }
    if (-not (Test-AndroidSdk $sdk)) {
        Write-Host '  installing Android SDK packages sequentially.' -ForegroundColor Yellow
        $cmd = '"' + $sdkManager + '" --sdk_root="' + $sdk + '" platform-tools "platforms;android-34" "build-tools;34.0.0"'
        $p2 = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', $cmd) -NoNewWindow -Wait -PassThru `
            -RedirectStandardInput $yes -RedirectStandardOutput (Join-Path $LogDir 'sdk-packages.log') -RedirectStandardError (Join-Path $LogDir 'sdk-packages.err')
        if ($p2.ExitCode -ne 0) { throw "sdkmanager package install failed ($($p2.ExitCode))" }
    }
    if (-not (Test-AndroidSdk $sdk)) { throw "Android SDK is incomplete at $sdk" }
    $script:DiscoveryCache.Remove('android')
    return $sdk
}

function Ensure-Node22 {
    $n = Find-Node22
    if ($n) { return $n }
    return Install-Node22
}

function Ensure-Jdk17 {
    $j = Find-Jdk17
    if ($j) { return $j }
    return Install-Jdk17
}

function Ensure-AndroidSdk {
    $a = Find-AndroidSdk
    if ($a) { return $a }
    return Install-AndroidSdk
}

function Start-CurlJob([string]$Name, [string[]]$Urls, [string]$Dest) {
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if (-not $curl) { return $null }
    Ensure-Dir (Split-Path -Parent $Dest)
    Remove-Item -LiteralPath $Dest -Force -ErrorAction SilentlyContinue
    $urlList = ($Urls -join "`n")
    return Start-Job -Name $Name -ArgumentList @($curl.Source, $urlList, $Dest) -ScriptBlock {
        param($curlExe, $urlList, $dest)
        foreach ($u in @($urlList -split "`n" | Where-Object { $_ })) {
            & $curlExe -L --fail --silent --show-error --connect-timeout 20 --max-time 1800 `
                --speed-limit 20480 --speed-time 30 -o $dest $u
            if ($LASTEXITCODE -eq 0) { exit 0 }
            Remove-Item -LiteralPath $dest -Force -ErrorAction SilentlyContinue
        }
        exit 1
    }
}

# Kick off all missing SDK archives at once before Ensure-* runs.  The
# Install-* functions still verify checksums and fall back to a normal
# download, so a failed prefetch only costs the same time as before.
function Invoke-SdkPrefetch {
    $jobs = @()
    if (-not (Get-Command curl.exe -ErrorAction SilentlyContinue)) { return }
    if (-not (Find-Node22)) {
        try {
            $dist = Get-NodeDistInfo
            $zip = Join-Path $DownloadDir $dist.Name
            $ok = (Test-Path -LiteralPath $zip) -and ((Get-Sha256 $zip) -eq $dist.Sha256.ToLowerInvariant())
            if (-not $ok) {
                $j = Start-CurlJob 'node' $dist.Urls $zip
                if ($j) { $jobs += $j }
            }
        } catch {}
    }
    if (-not (Find-Jdk17)) {
        try {
            $dist = Get-JdkDistInfo
            $zip = Join-Path $DownloadDir $dist.Name
            $ok = (Test-Path -LiteralPath $zip) -and ((Get-Sha256 $zip) -eq $dist.Sha256.ToLowerInvariant())
            if (-not $ok) {
                $j = Start-CurlJob 'jdk' $dist.Urls $zip
                if ($j) { $jobs += $j }
            }
        } catch {}
    }
    if (-not (Find-AndroidSdk)) {
        $sdk = if ($AndroidSdkDir) { $AndroidSdkDir } else { Join-Path $SdkDir 'android-sdk' }
        $sdkManager = Join-Path $sdk 'cmdline-tools\latest\bin\sdkmanager.bat'
        if (-not (Test-Path -LiteralPath $sdkManager)) {
            $zip = Join-Path $DownloadDir 'commandlinetools-win.zip'
            if (-not (Test-ZipArchive $zip)) {
                $j = Start-CurlJob 'cmdline-tools' @('https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip') $zip
                if ($j) { $jobs += $j }
            }
        }
    }
    if ($jobs.Count -eq 0) { return }
    Write-Host "  prefetching $($jobs.Count) SDK archive(s) in parallel..."
    try {
        $jobs | Wait-Job | Out-Null
        $jobs | Receive-Job -ErrorAction SilentlyContinue | Out-Null
    } finally {
        $jobs | Remove-Job -Force -ErrorAction SilentlyContinue
    }
}

function New-RandomBytes([int]$Count) {
    $bytes = New-Object byte[] $Count
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    return $bytes
}

function New-RandomToken([int]$Count = 32) {
    return ([Convert]::ToBase64String((New-RandomBytes $Count))).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function New-RandomBase64Key32 {
    return [Convert]::ToBase64String((New-RandomBytes 32))
}

function New-TotpSecret {
    $bytes = New-RandomBytes 20
    $alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
    $bits = 0; $value = 0; $out = ''
    foreach ($b in $bytes) {
        $value = ($value -shl 8) -bor $b
        $bits += 8
        while ($bits -ge 5) {
            $bits -= 5
            $out += $alphabet[($value -shr $bits) -band 31]
        }
    }
    if ($bits -gt 0) { $out += $alphabet[($value -shl (5 - $bits)) -band 31] }
    return $out
}

function Read-EnvFile([string]$Path) {
    $h = @{}
    if (Test-Path -LiteralPath $Path) {
        foreach ($line in (Get-Content -LiteralPath $Path)) {
            if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
                $h[$matches[1]] = $matches[2]
            }
        }
    }
    return $h
}

function Write-EnvFile([string]$Path, [hashtable]$Values) {
    $order = @('TZ', 'PORT', 'HTTP_BIND_HOST', 'HTTPS_BIND_HOST', 'HTTPS_PORT', 'ADMIN_PORT', 'ADMIN_BIND_HOST',
        'LOOPBACK_ADMIN', 'TRUST_PROXY', 'JWT_SECRET', 'DATA_KEY', 'REQUIRE_DATA_KEY', 'DB_PATH', 'RETENTION_DAYS',
        'ALLOW_REGISTRATION', 'CORS_ORIGIN', 'SMS_ENABLED', 'SMS_API_BASE', 'ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET',
        'ADMIN_MAIL_ENABLED', 'ADMIN_MAIL_HOST', 'ADMIN_MAIL_PORT', 'ADMIN_MAIL_USER', 'ADMIN_MAIL_PASS', 'ADMIN_MAIL_TO')
    $lines = @('# FinalTask local configuration. Keep this file private; never commit it.')
    foreach ($key in $order) {
        if ($Values.ContainsKey($key)) { $lines += "$key=$($Values[$key])" }
    }
    foreach ($key in $Values.Keys) {
        if ($order -notcontains $key) { $lines += "$key=$($Values[$key])" }
    }
    [System.IO.File]::WriteAllText($Path, ($lines -join "`n") + "`n", (New-Object System.Text.UTF8Encoding -ArgumentList $false))
}

function Configure-Server {
    Write-Step 'Server configuration'
    Ensure-Dir $ServerDir
    $envPath = Join-Path $ServerDir '.env'
    $envVals = Read-EnvFile $envPath
    # 部署标准时区固定北京时间（UTC+8），不随宿主机/浏览器时区变化
    $envVals['TZ'] = 'Asia/Shanghai'
    $generated = $false
    if (-not $envVals.ContainsKey('JWT_SECRET') -or -not $envVals['JWT_SECRET']) { $envVals['JWT_SECRET'] = New-RandomToken 32; $generated = $true }
    if (-not $envVals.ContainsKey('DATA_KEY') -or -not $envVals['DATA_KEY']) { $envVals['DATA_KEY'] = New-RandomBase64Key32; $generated = $true }
    if (-not $envVals.ContainsKey('ADMIN_PASSWORD') -or -not $envVals['ADMIN_PASSWORD']) { $envVals['ADMIN_PASSWORD'] = New-RandomToken 24; $generated = $true }
    if (-not $envVals.ContainsKey('ADMIN_TOTP_SECRET') -or -not $envVals['ADMIN_TOTP_SECRET']) { $envVals['ADMIN_TOTP_SECRET'] = New-TotpSecret; $generated = $true }
    if (-not $envVals.ContainsKey('PORT') -or -not $envVals['PORT']) { $envVals['PORT'] = [string]$ServerPort }
    if (-not $envVals.ContainsKey('HTTP_BIND_HOST')) { $envVals['HTTP_BIND_HOST'] = '0.0.0.0' }
    if (-not $envVals.ContainsKey('HTTPS_BIND_HOST')) { $envVals['HTTPS_BIND_HOST'] = 'off' }
    if (-not $envVals.ContainsKey('ADMIN_PORT')) { $envVals['ADMIN_PORT'] = 'off' }
    if (-not $envVals.ContainsKey('LOOPBACK_ADMIN')) { $envVals['LOOPBACK_ADMIN'] = '1' }
    if (-not $envVals.ContainsKey('TRUST_PROXY')) { $envVals['TRUST_PROXY'] = '0' }
    if (-not $envVals.ContainsKey('REQUIRE_DATA_KEY')) { $envVals['REQUIRE_DATA_KEY'] = '1' }
    if (-not $envVals.ContainsKey('DB_PATH')) { $envVals['DB_PATH'] = './data/todaylink.db' }
    if (-not $envVals.ContainsKey('RETENTION_DAYS')) { $envVals['RETENTION_DAYS'] = '30' }
    if (-not $envVals.ContainsKey('ALLOW_REGISTRATION')) { $envVals['ALLOW_REGISTRATION'] = 'true' }
    if (-not $envVals.ContainsKey('SMS_ENABLED')) { $envVals['SMS_ENABLED'] = '0' }
    if (-not $envVals.ContainsKey('ADMIN_MAIL_ENABLED')) { $envVals['ADMIN_MAIL_ENABLED'] = '0' }
    Write-EnvFile $envPath $envVals
    if ($generated) {
        Write-Host '  generated server/.env with random JWT/DATA keys and admin credentials.'
    } else {
        Write-Host '  kept existing server/.env.'
    }
    return $envVals
}

function Install-BetterSqlitePrebuild([int]$NodeMajor) {
    $module = Join-Path $ServerDir 'node_modules\better-sqlite3'
    if (-not (Test-Path -LiteralPath $module)) { return }
    $pkg = Get-Content -LiteralPath (Join-Path $module 'package.json') -Raw | ConvertFrom-Json
    $abi = if ($NodeMajor -eq 22) { 127 } elseif ($NodeMajor -eq 20) { 115 } else { 0 }
    if (-not $abi) { throw "unsupported Node ABI for better-sqlite3: $NodeMajor" }
    $name = "better-sqlite3-v$($pkg.version)-node-v$abi-win32-x64.tar.gz"
    $urls = @(
        "https://cdn.npmmirror.com/binaries/better-sqlite3/v$($pkg.version)/$name",
        "https://github.com/WiseLibs/better-sqlite3/releases/download/v$($pkg.version)/$name"
    )
    $tgz = Join-Path $DownloadDir $name
    $downloaded = $false
    foreach ($url in $urls) {
        try {
            Invoke-Download $url $tgz | Out-Null
            $downloaded = $true
            break
        } catch {
            Write-Host "  prebuild download failed from $url" -ForegroundColor Yellow
        }
    }
    if (-not $downloaded) { throw 'cannot download the better-sqlite3 prebuild' }
    $tar = Get-Command tar.exe -ErrorAction SilentlyContinue
    if (-not $tar) { throw 'tar.exe is required to unpack the better-sqlite3 prebuild' }
    Push-Location $module
    try {
        & $tar.Source -xzf $tgz
        if ($LASTEXITCODE -ne 0) {
            Remove-Item -LiteralPath $tgz -Force -ErrorAction SilentlyContinue
            throw "tar failed unpacking better-sqlite3 prebuild ($LASTEXITCODE)"
        }
    } finally { Pop-Location }
}

function Build-Server {
    Write-Step 'Build server'
    $node = Ensure-Node22
    $npm = Join-Path $node.Dir 'npm.cmd'
    if (-not (Test-Path -LiteralPath $npm)) { throw "npm.cmd not found in $($node.Dir)" }
    $env:Path = "$($node.Dir);$($env:Path)"
    $env:NPM_CONFIG_CACHE = Join-Path $RuntimeDir 'npm-cache'
    Ensure-Dir $env:NPM_CONFIG_CACHE
    $lockFile = Join-Path $ServerDir 'package-lock.json'
    $lockHash = Get-Sha256 $lockFile
    $marker = Join-Path $ServerDir 'node_modules\.finaltask-lock.sha256'
    $native = Join-Path $ServerDir 'node_modules\better-sqlite3\build\Release\better_sqlite3.node'
    Push-Location $ServerDir
    try {
        $depsReady = $false
        if ((Test-Path -LiteralPath $marker) -and (Test-Path -LiteralPath (Join-Path $ServerDir 'node_modules'))) {
            $recorded = ''
            try { $recorded = (Get-Content -LiteralPath $marker -Raw).Trim() } catch {}
            if ($recorded -eq $lockHash) {
                Write-Host '  dependencies already match package-lock.json; skipping npm ci.'
                $depsReady = $true
            }
        }
        if (-not $depsReady) {
            # --ignore-scripts avoids better-sqlite3's prebuild-install fallback
            # to node-gyp (which can sit on GitHub downloads and then fail
            # without MSVC); the official prebuild is fetched from npmmirror
            # right below instead.  esbuild's platform binary ships as an
            # optional dependency and needs no install script.
            & $npm ci --no-audit --no-fund --ignore-scripts
            if ($LASTEXITCODE -ne 0) {
                Write-Host '  npm ci failed; retrying via the npmmirror registry.' -ForegroundColor Yellow
                & $npm ci --no-audit --no-fund --ignore-scripts --registry=https://registry.npmmirror.com
                if ($LASTEXITCODE -ne 0) {
                    Write-Host '  npm ci failed; retrying with lifecycle scripts enabled.' -ForegroundColor Yellow
                    & $npm ci --no-audit --no-fund --registry=https://registry.npmmirror.com
                    if ($LASTEXITCODE -ne 0) { throw "npm ci failed ($LASTEXITCODE)" }
                }
            }
            Set-Content -LiteralPath $marker -Value $lockHash -Encoding ASCII
        }
        if (-not (Test-Path -LiteralPath $native)) {
            Write-Host '  better-sqlite3 native module missing; fetching the official prebuild.' -ForegroundColor Yellow
            try { Install-BetterSqlitePrebuild $node.Major } catch {
                Write-Host "  prebuild fetch failed: $($_.Exception.Message)" -ForegroundColor Yellow
                & $npm rebuild better-sqlite3
            }
        }
        if (-not (Test-Path -LiteralPath $native)) {
            Write-Host '  warning: better-sqlite3 native module is missing; server start may fail.' -ForegroundColor Yellow
        }
        # Incremental skip: re-running setup without source changes does not
        # need to invoke tsc again.
        $distIndex = Join-Path $ServerDir 'dist\index.js'
        $needBuild = $true
        if (Test-Path -LiteralPath $distIndex) {
            $distTime = (Get-Item -LiteralPath $distIndex).LastWriteTimeUtc
            $newerSrc = Get-ChildItem -LiteralPath (Join-Path $ServerDir 'src') -Recurse -File -ErrorAction SilentlyContinue |
                Where-Object { $_.LastWriteTimeUtc -gt $distTime } | Select-Object -First 1
            $cfgNewer = ((Get-Item -LiteralPath (Join-Path $ServerDir 'package.json')).LastWriteTimeUtc -gt $distTime) -or
                        ((Get-Item -LiteralPath (Join-Path $ServerDir 'tsconfig.json')).LastWriteTimeUtc -gt $distTime)
            if (-not $newerSrc -and -not $cfgNewer) { $needBuild = $false }
        }
        if ($needBuild) {
            & $npm run build
            if ($LASTEXITCODE -ne 0) { throw "npm run build failed ($LASTEXITCODE)" }
        } else {
            Write-Host '  server/dist is up to date; skipping tsc.'
        }
    } finally { Pop-Location }
    Write-Host '  server/dist ready.'
}

function New-ReleaseKeystore([string]$JdkDir) {
    Write-Step 'Create local release keystore'
    $dir = Join-Path $RuntimeDir 'keystore'
    Ensure-Dir $dir
    $ks = Join-Path $dir 'finaltask-release.jks'
    $props = Join-Path $AndroidDir 'keystore.properties'
    if ((Test-Path -LiteralPath $ks) -and (Test-Path -LiteralPath $props)) { return }
    $password = New-RandomToken 18
    $keytool = Join-Path $JdkDir 'bin\keytool.exe'
    if (-not (Test-Path -LiteralPath $keytool)) { throw 'keytool.exe not found' }
    & $keytool -genkeypair -v -keystore $ks -alias finaltask -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass $password -keypass $password -dname 'CN=FinalTask, OU=Mobile, O=FinalTask, L=Local, ST=Local, C=CN'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
    $text = @(
        '# Generated locally by tools/Setup-FinalTask.ps1. Back it up; never commit.',
        'storeFile=' + ($ks -replace '\\', '/'),
        'storePassword=' + $password,
        'keyAlias=finaltask',
        'keyPassword=' + $password
    ) -join "`n"
    [System.IO.File]::WriteAllText($props, $text + "`n", (New-Object System.Text.UTF8Encoding -ArgumentList $false))
    Write-Host "  keystore: $ks"
    Write-Host '  BACK UP the keystore and keystore.properties; losing them prevents APK updates.'
}

function Build-Android {
    Write-Step 'Build Android client'
    $jdk = Ensure-Jdk17
    $sdk = Ensure-AndroidSdk
    Ensure-Dir $LogDir
    $env:JAVA_HOME = $jdk.Dir
    $env:ANDROID_HOME = $sdk
    $env:ANDROID_SDK_ROOT = $sdk
    $env:GRADLE_USER_HOME = (Join-Path $RuntimeDir 'gradle')
    $env:ANDROID_USER_HOME = (Join-Path $RuntimeDir 'android-user')
    Ensure-Dir $env:ANDROID_USER_HOME
    $env:GRADLE_OPTS = "-Duser.home=$RuntimeDir"
    $localProps = Join-Path $AndroidDir 'local.properties'
    $sdkForProps = $sdk -replace '\\', '/'
    # 保留本机 local.properties 里已有的高德 Key：不能因为 Setup 脚本重建文件就把它们抹掉。
    $existingProps = @{}
    if (Test-Path -LiteralPath $localProps) {
        foreach ($propLine in (Get-Content -LiteralPath $localProps -ErrorAction SilentlyContinue)) {
            if ($propLine -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
                $existingProps[$matches[1]] = $matches[2].Trim()
            }
        }
    }
    $propLines = @("sdk.dir=$sdkForProps")
    $effectiveAmapKey = if ($AmapKey) { $AmapKey } else { [string]$existingProps['AMAP_KEY'] }
    $effectiveAmapWebKey = if ($AmapWebKey) { $AmapWebKey } else { [string]$existingProps['AMAP_WEB_KEY'] }
    if ($effectiveAmapKey) { $propLines += "AMAP_KEY=$effectiveAmapKey" }
    if ($effectiveAmapWebKey) { $propLines += "AMAP_WEB_KEY=$effectiveAmapWebKey" }
    [System.IO.File]::WriteAllText($localProps, (($propLines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding -ArgumentList $false))
    if ($Release) { New-ReleaseKeystore $jdk.Dir }
    Push-Location $AndroidDir
    try {
        $task = if ($Release) { 'assembleRelease' } else { 'assembleDebug' }
        # Keep the Gradle daemon alive so repeated setup/start runs reuse the
        # warm JVM and incremental build cache instead of paying a cold start
        # every time (--no-daemon was forcing that on every invocation).
        $gradleArgs = @($task, '--console=plain', '--no-watch-fs')
        $gradleArgs += "-PMAP_MODE=$MapMode"
        if ($AmapKey) { $gradleArgs += "-PAMAP_KEY=$AmapKey" }
        if ($AmapWebKey) { $gradleArgs += "-PAMAP_WEB_KEY=$AmapWebKey" }
        & (Join-Path $AndroidDir 'gradlew.bat') @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Gradle $task failed ($LASTEXITCODE)" }
    } finally { Pop-Location }
    $apkDir = if ($Release) { Join-Path $AndroidDir 'app\build\outputs\apk\release' } else { Join-Path $AndroidDir 'app\build\outputs\apk\debug' }
    $apk = if ($Release) { Join-Path $apkDir 'app-release.apk' } else { Join-Path $apkDir 'app-debug.apk' }
    if (-not (Test-Path -LiteralPath $apk)) { throw "APK not found: $apk" }
    $outDir = Join-Path $RuntimeDir 'dist'
    Ensure-Dir $outDir
    $suffix = if ($Release) { 'release' } else { 'debug' }
    $target = Join-Path $outDir ("FinalTask-$suffix.apk")
    Copy-Item -LiteralPath $apk -Destination $target -Force
    Write-Host "  APK: $target"
    if ($InstallApk) {
        $adb = Join-Path $sdk 'platform-tools\adb.exe'
        if (Test-Path -LiteralPath $adb) {
            & $adb install -r $target
            if ($LASTEXITCODE -ne 0) { Write-Host '  adb install failed; install the APK manually.' -ForegroundColor Yellow }
        } else {
            Write-Host '  adb not found; install the APK manually.' -ForegroundColor Yellow
        }
    }
    return $target
}

function Get-LanAddress {
    if ($script:LanCache) { return $script:LanCache }
    try {
        $ips = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
            Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.)' -and $_.PrefixOrigin -ne 'WellKnown' }
        $ip = $ips | Where-Object { $_.IPAddress -match '^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)' } | Select-Object -First 1
        if (-not $ip) { $ip = $ips | Select-Object -First 1 }
        if ($ip) { $script:LanCache = $ip.IPAddress; return $script:LanCache }
    } catch {}
    $script:LanCache = '127.0.0.1'
    return $script:LanCache
}

function Start-Server {
    Write-Step 'Start server'
    if (-not (Test-Path -LiteralPath (Join-Path $ServerDir '.env'))) {
        Write-Host '  server/.env missing; generating configuration.'
        [void](Configure-Server)
    }
    if (-not (Test-Path -LiteralPath (Join-Path $ServerDir 'dist\index.js'))) {
        Write-Host '  server/dist missing; building the server first.'
        Build-Server
    }
    $node = Ensure-Node22
    $envVals = Read-EnvFile (Join-Path $ServerDir '.env')
    $port = if ($envVals.ContainsKey('PORT')) { [int]$envVals['PORT'] } else { $ServerPort }
    if (Test-Path -LiteralPath $PidFile) {
        $old = Get-Content -LiteralPath $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($old -and (Get-Process -Id ([int]$old) -ErrorAction SilentlyContinue)) {
            Write-Host "  server already running (PID $old)"
            return
        }
        Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
    }
    $existing = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($existing) { throw "port $port is already in use" }
    Ensure-Dir $LogDir
    $out = Join-Path $LogDir 'server.out.log'
    $err = Join-Path $LogDir 'server.err.log'
    $p = Start-Process -FilePath $node.Exe -ArgumentList @('dist/index.js') -WorkingDirectory $ServerDir -PassThru `
        -WindowStyle Hidden -RedirectStandardOutput $out -RedirectStandardError $err
    Set-Content -LiteralPath $PidFile -Value $p.Id -Encoding ASCII
    $ok = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $r = Invoke-WebRequest -Uri "http://127.0.0.1:$port/api/health" -UseBasicParsing -TimeoutSec 3
            if ($r.StatusCode -eq 200) { $ok = $true; break }
        } catch {}
    }
    if (-not $ok) {
        Write-Host "  health check failed; see $err" -ForegroundColor Yellow
    } else {
        Write-Host "  server started (PID $($p.Id))"
    }
    $lan = Get-LanAddress
    Write-Host "  LAN URL:   http://${lan}:$port"
    Write-Host "  Local URL: http://127.0.0.1:$port"
    Write-Host "  Admin:     http://127.0.0.1:$port/admin (loopback only in local mode)"
    if ($envVals.ContainsKey('ADMIN_PASSWORD')) { Write-Host "  Admin user: admin" }
    if ($envVals.ContainsKey('ADMIN_PASSWORD')) { Write-Host "  Admin password: $($envVals['ADMIN_PASSWORD'])" }
    if ($envVals.ContainsKey('ADMIN_TOTP_SECRET')) {
        Write-Host "  TOTP secret: $($envVals['ADMIN_TOTP_SECRET'])"
        Write-Host "  TOTP URI: otpauth://totp/FinalTask%20Admin:admin?secret=$($envVals['ADMIN_TOTP_SECRET'])&issuer=FinalTask%20Admin"
    }
}

function Stop-Server {
    Write-Step 'Stop server'
    if (-not (Test-Path -LiteralPath $PidFile)) { Write-Host '  no PID file'; return }
    $pidValue = (Get-Content -LiteralPath $PidFile | Select-Object -First 1)
    if ($pidValue) {
        $p = Get-Process -Id ([int]$pidValue) -ErrorAction SilentlyContinue
        if ($p) { Stop-Process -Id $p.Id -Force; Write-Host "  stopped PID $($p.Id)" }
    }
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
}

function Show-Status {
    $n = Find-Node22; $j = Find-Jdk17; $a = Find-AndroidSdk
    Write-Host "Node 20/22: $(if ($n) { $n.Version + ' @ ' + $n.Dir } else { 'missing' })"
    Write-Host "JDK 17:     $(if ($j) { 'major ' + $j.Major + ' @ ' + $j.Dir } else { 'missing' })"
    Write-Host "Android 34: $(if ($a) { $a } else { 'missing' })"
    $envPath = Join-Path $ServerDir '.env'
    Write-Host "Server env: $(if (Test-Path -LiteralPath $envPath) { 'present' } else { 'missing' })"
    if (Test-Path -LiteralPath $PidFile) {
        $pidValue = Get-Content -LiteralPath $PidFile | Select-Object -First 1
        $p = if ($pidValue) { Get-Process -Id ([int]$pidValue) -ErrorAction SilentlyContinue } else { $null }
        Write-Host "Server:     $(if ($p) { 'running PID ' + $p.Id } else { 'stopped' })"
    } else { Write-Host 'Server:     stopped' }
}

# ---------------------------------------------------------------------------
# Mode dispatch
# ---------------------------------------------------------------------------
Write-Host "FinalTask setup - root: $Root" -ForegroundColor Green

if ($Mode -eq 'status') { Show-Status; exit 0 }
if ($Mode -eq 'stop') { Stop-Server; exit 0 }
if ($Mode -eq 'check') {
    Show-Status
    $missing = (-not (Find-Node22)) -or (-not (Find-Jdk17)) -or (-not (Find-AndroidSdk))
    if ($missing) { Write-Host 'Some SDKs are missing; run with -Mode sdk or -Mode all.' -ForegroundColor Yellow; exit 1 }
    Write-Host 'All required SDKs are present.' -ForegroundColor Green
    exit 0
}
if ($Mode -eq 'configure') { $envVals = Configure-Server; exit 0 }
if ($Mode -eq 'build-server') { Build-Server; exit 0 }
if ($Mode -eq 'start') { Start-Server; exit 0 }

if ($Mode -eq 'sdk') {
    Invoke-SdkPrefetch
    $n = Ensure-Node22
    $j = Ensure-Jdk17
    $a = Ensure-AndroidSdk
    Write-Host "Node: $($n.Dir)"
    Write-Host "JDK:  $($j.Dir)"
    Write-Host "SDK:  $a"
    exit 0
}

if ($Mode -eq 'build-android') {
    if (-not $AmapKey -and -not $NonInteractive) {
        $AmapKey = Read-Host 'AMap (Gaode Maps, lbs.amap.com) Android SDK key (empty = auto: lite build unless a key is saved in local.properties)'
    }
    if (-not $AmapWebKey -and -not $NonInteractive) {
        $AmapWebKey = Read-Host 'AMap (Gaode Maps) Web service key for reverse geocoding (leave empty)'
    }
    $apk = Build-Android
    Write-Host "Done: $apk"
    exit 0
}

# Mode = all
Invoke-SdkPrefetch
$node = Ensure-Node22
$jdk = Ensure-Jdk17
$sdk = Ensure-AndroidSdk
if (-not $AmapKey -and -not $NonInteractive) {
    $AmapKey = Read-Host 'AMap (Gaode Maps, lbs.amap.com) Android SDK key (empty = auto: lite build unless a key is saved in local.properties)'
}
if (-not $AmapWebKey -and -not $NonInteractive) {
    $AmapWebKey = Read-Host 'AMap (Gaode Maps) Web service key for reverse geocoding (leave empty)'
}
$envVals = Configure-Server
Build-Server
$apk = Build-Android
if (-not $NoStart) { Start-Server }
Write-Host ""
Write-Host 'FinalTask is ready.' -ForegroundColor Green
Write-Host "  Server URL for the Android client: http://$(Get-LanAddress):$($envVals['PORT'])"
Write-Host "  Admin console (this PC only):     http://127.0.0.1:$($envVals['PORT'])/admin"
Write-Host "  Admin account: admin"
Write-Host "  Admin password: $($envVals['ADMIN_PASSWORD'])"
Write-Host "  TOTP secret:    $($envVals['ADMIN_TOTP_SECRET'])"
Write-Host "  APK:            $apk"
Write-Host ''
Write-Host 'Keep server/.env, .runtime/, keystore.properties and the keystore private.' -ForegroundColor Yellow
