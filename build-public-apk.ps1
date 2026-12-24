# Build a clean PUBLIC release APK (scenic sample photos only, zero personal photos, zero API keys)
# Safely preserves local assets/photos and assets/config.json via try/finally.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$androidDir = Join-Path $root "android-app"
$assetsDir = Join-Path $androidDir "app\src\main\assets"
$photosDir = Join-Path $assetsDir "photos"
$webAssets = Join-Path $assetsDir "web\assets"
$configPath = Join-Path $assetsDir "config.json"
$outDir = Join-Path $root "docs\downloads"
$outApk = Join-Path $outDir "CountertopPictureShow_v1.10.apk"

# Locate JDK 17
$jdkCandidates = @(
  (Join-Path $root "tools\jdk-17"),
  "C:\Users\gmasc\Documents\Antigravity\REA\tools\jdk-17",
  $env:JAVA_HOME
)
$jdk = $jdkCandidates | Where-Object { $_ -and (Test-Path (Join-Path $_ "bin\java.exe")) } | Select-Object -First 1
if (-not $jdk) { throw "JDK 17 not found. Install JDK 17 or set JAVA_HOME." }

# Locate Gradle 8.10.2
$gradleCandidates = @(
  (Join-Path $root "tools\gradle-8.10.2\bin\gradle.bat"),
  "C:\Users\gmasc\Documents\Antigravity\REA\tools\gradle-8.10.2\bin\gradle.bat"
)
$gradle = $gradleCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $gradle) { throw "Gradle 8.10.2 not found." }

$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = "C:\Users\gmasc\AppData\Local\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

$backupTag = [guid]::NewGuid().ToString("N").Substring(0, 8)
$photosBackup = Join-Path $androidDir ".tmp_photos_backup_$backupTag"
$configBackup = Join-Path $androidDir ".tmp_config_backup_$backupTag.json"
$hadPhotos = Test-Path $photosDir
$hadConfig = Test-Path $configPath

try {
  if ($hadPhotos) { Move-Item -LiteralPath $photosDir -Destination $photosBackup }
  if ($hadConfig) { Move-Item -LiteralPath $configPath -Destination $configBackup }

  # Populate public scenic sample photos (landscape + portrait for dual-frame demo)
  New-Item -ItemType Directory -Force -Path $photosDir | Out-Null
  $samples = @(
    @{ src="bg_spring.jpg"; dst="sample_01_spring_meadow.jpg" },
    @{ src="bg_summer.jpg"; dst="sample_02_summer_coast.jpg" },
    @{ src="bg_fall.jpg"; dst="sample_03_autumn_forest.jpg" },
    @{ src="bg_winter.jpg"; dst="sample_04_winter_pines.jpg" },
    @{ src="weather_sunny.jpg"; dst="sample_05_golden_sun.jpg" },
    @{ src="weather_twilight.jpg"; dst="sample_06_twilight_dusk.jpg" },
    @{ src="weather_night_clear.jpg"; dst="sample_07_starry_night.jpg" },
    @{ src="weather_snow.jpg"; dst="sample_08_snowfall.jpg" },
    @{ src="weather_rain.jpg"; dst="sample_09_rainy_glass.jpg" },
    @{ src="bg_christmas.jpg"; dst="sample_10_hearth_holiday.jpg" },
    @{ src="bg_thanksgiving.jpg"; dst="sample_11_harvest_table.jpg" }
  )
  foreach ($s in $samples) {
    $srcFile = Join-Path $webAssets $s.src
    if (Test-Path $srcFile) {
      Copy-Item -Force $srcFile (Join-Path $photosDir $s.dst)
    }
  }
  Set-Content -Path $configPath -Value '{"GEMINI_API_KEY":""}' -Encoding UTF8

  Write-Host "Building clean PUBLIC APK (scenic samples only, no secrets)..."
  Push-Location $androidDir
  try {
    & $gradle clean assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
  } finally {
    Pop-Location
  }

  New-Item -ItemType Directory -Force -Path $outDir | Out-Null
  $apkBuilt = Join-Path $androidDir "app\build\outputs\apk\debug\app-debug.apk"
  Copy-Item -Force $apkBuilt $outApk

  # Self-verify APK contains ONLY scenic samples and NO API key
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $zip = [System.IO.Compression.ZipFile]::OpenRead($outApk)
  try {
    $cfgEntry = $zip.GetEntry("assets/config.json")
    $sr = New-Object System.IO.StreamReader($cfgEntry.Open())
    $cfgTxt = $sr.ReadToEnd(); $sr.Close()
    if ($cfgTxt -notmatch '"GEMINI_API_KEY"\s*:\s*""') { throw "SECURITY ABORT: Non-empty API key detected in public APK!" }
    $nonSample = $zip.Entries | Where-Object { $_.FullName -like "assets/photos/*" -and $_.FullName -notlike "assets/photos/sample_*" }
    if ($nonSample) { throw "PRIVACY ABORT: Non-sample photo detected in public APK: $($nonSample[0].FullName)" }
    $sampleCount = ($zip.Entries | Where-Object { $_.FullName -like "assets/photos/sample_*" }).Count
  } finally { $zip.Dispose() }

  $sizeMb = [math]::Round((Get-Item $outApk).Length / 1MB, 1)
  Write-Host "Verified clean Public APK: $outApk ($sizeMb MB, $sampleCount scenic samples, 0 secrets)"
} finally {
  # Always restore personal local photos & config.json untouched!
  if (Test-Path $photosDir) { Remove-Item -Recurse -Force $photosDir }
  if ($hadPhotos -and (Test-Path $photosBackup)) { Move-Item -LiteralPath $photosBackup -Destination $photosDir }
  if (Test-Path $configPath) { Remove-Item -Force $configPath }
  if ($hadConfig -and (Test-Path $configBackup)) { Move-Item -LiteralPath $configBackup -Destination $configPath }
  Write-Host "Restored local assets/photos and assets/config.json cleanly."
}
