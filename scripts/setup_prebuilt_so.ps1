# Setup Prebuilt Native Library for HisnGram / Puregram (Windows PowerShell)
# Target: TMessagesProj/src/main/jniLibs/arm64-v8a/libtmessages.49.so

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = (Get-Item "$scriptDir\..").FullName
$targetDir = "$rootDir\TMessagesProj\src\main\jniLibs\arm64-v8a"
$targetFile = "$targetDir\libtmessages.49.so"
$releaseTag = "v13.1.1"
$remoteUrl = "https://github.com/dr-mohammed-hamed/puregram/releases/download/$releaseTag/libtmessages.49.so"

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host " HisnGram / Puregram Native Library Setup (arm64-v8a)" -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

if (Test-Path $targetFile) {
    $size = (Get-Item $targetFile).Length
    if ($size -gt 10000000) {
        Write-Host " [OK] Prebuilt native library already exists: $targetFile ($([math]::Round($size / 1MB, 2)) MB)" -ForegroundColor Green
        exit 0
    }
}

if (!(Test-Path $targetDir)) {
    New-Item -ItemType Directory -Path $targetDir -Force | Out-Null
}

# Step 1: Check if an APK exists locally in repository root to extract from
$localApks = Get-ChildItem -Path $rootDir -Filter "*.apk" -File
foreach ($apk in $localApks) {
    try {
        Write-Host " Attempting extraction from local APK: $($apk.Name)..." -ForegroundColor Yellow
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead($apk.FullName)
        $entry = $zip.Entries | Where-Object { $_.FullName -eq "lib/arm64-v8a/libtmessages.49.so" }
        if ($entry) {
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $targetFile, $true)
            $zip.Dispose()
            $extractedSize = (Get-Item $targetFile).Length
            Write-Host " [SUCCESS] Extracted libtmessages.49.so from local APK ($([math]::Round($extractedSize / 1MB, 2)) MB)!" -ForegroundColor Green
            exit 0
        }
        $zip.Dispose()
    } catch {
        # Ignore and try next source
    }
}

# Step 2: Download from GitHub Release
Write-Host " Downloading prebuilt libtmessages.49.so from GitHub Releases..." -ForegroundColor Yellow
Write-Host " URL: $remoteUrl" -ForegroundColor Gray

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri $remoteUrl -OutFile $targetFile -UseBasicParsing
    $downloadedSize = (Get-Item $targetFile).Length
    if ($downloadedSize -lt 10000000) {
        Remove-Item $targetFile -Force -ErrorAction SilentlyContinue
        throw "Downloaded file is too small or corrupt ($downloadedSize bytes). Please check release URL."
    }
    Write-Host " [SUCCESS] Downloaded libtmessages.49.so ($([math]::Round($downloadedSize / 1MB, 2)) MB) successfully!" -ForegroundColor Green
} catch {
    Write-Host " [ERROR] Failed to download automatically: $_" -ForegroundColor Red
    Write-Host ""
    Write-Host " Manual Alternative:" -ForegroundColor Yellow
    Write-Host "  1. Download libtmessages.49.so from the GitHub Releases page ($releaseTag)."
    Write-Host "  2. Place it in: TMessagesProj/src/main/jniLibs/arm64-v8a/libtmessages.49.so"
    Write-Host "  3. Or set 'puregram.usePrebuiltSo=false' in gradle.properties to build from C++ source via NDK."
    exit 1
}
