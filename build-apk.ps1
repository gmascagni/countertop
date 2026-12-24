# Build Android Tablet Photo Viewer APK and sync to web-server/public
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$androidDir = Join-Path $root "android-app"
$webPublic = Join-Path $root "web-server\public"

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

# Sync web UI from android-app -> web-server/public
Copy-Item -Force (Join-Path $androidDir "app\src\main\assets\web\index.html") (Join-Path $webPublic "index.html")
Copy-Item -Force (Join-Path $androidDir "app\src\main\assets\web\upload.html") (Join-Path $webPublic "upload.html")

Write-Host "Building APK with JDK: $jdk"
Push-Location $androidDir
try {
  & $gradle clean assembleDebug --no-daemon
  if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
} finally {
  Pop-Location
}

$apkOut = Join-Path $androidDir "app\build\outputs\apk\debug\app-debug.apk"
$apkPublished = Join-Path $webPublic "CountertopPictureShow_v1.10.apk"
Copy-Item -Force $apkOut $apkPublished

$sizeMb = [math]::Round((Get-Item $apkPublished).Length / 1MB, 1)
Write-Host ""
Write-Host "Build succeeded: $apkPublished ($sizeMb MB)"
Write-Host "Start the Wi-Fi installer with: node web-server/server.js"
