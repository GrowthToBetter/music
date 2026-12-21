param(
  [switch]$Install,
  [switch]$SkipRust
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$RustDir = Join-Path $Root 'rust-core'
$AppDir = Join-Path $Root 'android-app'
$BuildDir = Join-Path $Root 'build'
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }

$BuildTools = Join-Path $Sdk 'build-tools\35.0.0'
$AndroidJar = Join-Path $Sdk 'platforms\android-35\android.jar'
$Aapt2 = Join-Path $BuildTools 'aapt2.exe'
$D8 = Join-Path $BuildTools 'd8.bat'
$ZipAlign = Join-Path $BuildTools 'zipalign.exe'
$ApkSigner = Join-Path $BuildTools 'apksigner.bat'

if (-not (Test-Path $AndroidJar)) { throw "android.jar tidak ditemukan di $AndroidJar" }

foreach ($cleanDir in @("$BuildDir\gen", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat")) {
  if (Test-Path $cleanDir) { Remove-Item -Recurse -Force $cleanDir }
}
New-Item -ItemType Directory -Force -Path "$BuildDir\gen\id\lokalfm\app", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat", "$BuildDir\apk_stage" | Out-Null

# 0. Inject unified Supabase DATABASE_URL from workspace .env into gitignored build/gen/BuildSecrets.java
$EnvFile = Join-Path (Split-Path -Parent $Root) '.env'
$DbUrl = ''
if (Test-Path $EnvFile) {
  $envText = Get-Content $EnvFile -Raw
  if ($envText -match '(?m)^DATABASE_URL="?([^"\r\n]+)"?') {
    $DbUrl = $Matches[1]
  }
}
$escapedDb = $DbUrl.Replace('\', '\\').Replace('"', '\"')
$secretsJava = @"
package id.lokalfm.app;

public final class BuildSecrets {
    public static final String SUPABASE_DATABASE_URL = "$escapedDb";
}
"@
[System.IO.File]::WriteAllText("$BuildDir\gen\id\lokalfm\app\BuildSecrets.java", $secretsJava, [System.Text.UTF8Encoding]::new($false))

# 1. Cross-compile Rust core (.so) for ARM64 & ARMv7 (low-spec Android phones) if NDK is available
$NdkDir = $env:ANDROID_NDK_HOME
if (-not $NdkDir -and (Test-Path "$Sdk\ndk")) {
  $latest = Get-ChildItem "$Sdk\ndk" -Directory | Sort-Object Name -Descending | Select-Object -First 1
  if ($latest) { $NdkDir = $latest.FullName }
}

$BuiltNativeLibs = @()
if (-not $SkipRust) {
  if (-not $NdkDir -or -not (Test-Path $NdkDir)) {
    Write-Warning "Android NDK belum terpasang (ANDROID_NDK_HOME kosong). Melewati kompilasi .so ARM; gunakan -SkipRust atau pasang NDK terlebih dahulu."
  } else {
    $Prebuilt = Join-Path $NdkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin'
    $Targets = @(
      @{ Rust = 'aarch64-linux-android'; Abi = 'arm64-v8a'; Linker = (Join-Path $Prebuilt 'aarch64-linux-android24-clang.cmd') },
      @{ Rust = 'armv7-linux-androideabi'; Abi = 'armeabi-v7a'; Linker = (Join-Path $Prebuilt 'armv7a-linux-androideabi24-clang.cmd') }
    )
    $InstalledTargets = (& rustup target list --installed) -join "`n"
    Push-Location $RustDir
    try {
      foreach ($t in $Targets) {
        if ($InstalledTargets -notmatch $t.Rust) {
          Write-Warning "Target rustup $($t.Rust) belum terpasang. Jalankan: rustup target add $($t.Rust)"
          continue
        }
        $envVar = "CARGO_TARGET_" + ($t.Rust.ToUpper() -replace '-', '_') + "_LINKER"
        Set-Item -Path "env:$envVar" -Value $t.Linker
        Write-Host "[Rust] Building $($t.Rust) -> $($t.Abi)..."
        & cargo build --release --target $t.Rust
        if ($LASTEXITCODE -ne 0) { throw "Cargo build gagal untuk $($t.Rust)" }
        $soSrc = Join-Path $RustDir "target\$($t.Rust)\release\liblokalfm_core.so"
        $soDstDir = Join-Path $BuildDir "apk_stage\lib\$($t.Abi)"
        New-Item -ItemType Directory -Force -Path $soDstDir | Out-Null
        Copy-Item -Force $soSrc (Join-Path $soDstDir 'liblokalfm_core.so')
        $BuiltNativeLibs += $t.Abi
      }
    } finally {
      Pop-Location
    }
  }
}

# 2. Compile Android resources with aapt2
Write-Host '[Android] Compiling resources (aapt2)...'
& $Aapt2 compile --dir (Join-Path $AppDir 'res') -o "$BuildDir\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile gagal' }

$BaseApk = Join-Path $BuildDir 'base.apk'
& $Aapt2 link `
  -I $AndroidJar `
  --manifest (Join-Path $AppDir 'AndroidManifest.xml') `
  --java "$BuildDir\gen" `
  -o $BaseApk `
  "$BuildDir\res_flat\res.zip" `
  --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link gagal' }

# 3. Compile Java sources -> .class -> classes.dex
Write-Host '[Android] Compiling Java sources (javac -> d8)...'
$JavaFiles = @(Get-ChildItem "$AppDir\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }) +
             @(Get-ChildItem "$BuildDir\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& javac --release 11 -classpath $AndroidJar -d "$BuildDir\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac gagal' }

$ClassFiles = Get-ChildItem "$BuildDir\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $D8 --min-api 24 --lib $AndroidJar --output "$BuildDir\dex" $ClassFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 gagal' }

# 4. Merge classes.dex and Rust lib/*/*.so into APK (using jar tool from JDK)
Write-Host '[Android] Packaging APK...'
Copy-Item -Force $BaseApk "$BuildDir\unaligned.apk"
Copy-Item -Force "$BuildDir\dex\classes.dex" "$BuildDir\apk_stage\classes.dex"
Push-Location "$BuildDir\apk_stage"
try {
  $Entries = @('classes.dex')
  if (Test-Path 'lib') { $Entries += 'lib' }
  & jar uf "$BuildDir\unaligned.apk" $Entries
  if ($LASTEXITCODE -ne 0) { throw 'jar update APK gagal' }
} finally {
  Pop-Location
}

# 5. Zipalign + Sign with local debug keystore
$AlignedApk = Join-Path $BuildDir 'lokalfm-aligned.apk'
$FinalApk = Join-Path $BuildDir 'lokalfm-debug.apk'
if (Test-Path $AlignedApk) { Remove-Item -Force $AlignedApk }
& $ZipAlign -f 4 "$BuildDir\unaligned.apk" $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'zipalign gagal' }

$Keystore = Join-Path $BuildDir 'debug.keystore'
if (-not (Test-Path $Keystore)) {
  & keytool -genkeypair -v -keystore $Keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=LokalFM Debug,O=LokalFM,C=ID" | Out-Null
}

& $ApkSigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android --out $FinalApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner gagal' }

$apkSizeKB = [Math]::Round((Get-Item $FinalApk).Length / 1024, 1)
Write-Host "[OK] APK siap: $FinalApk ($apkSizeKB KB) | Native ABIs: $(if ($BuiltNativeLibs.Count) { $BuiltNativeLibs -join ', ' } else { 'NONE (NDK belum terpasang)' })"

# 6. Optional ADB deploy & reverse port forward
if ($Install) {
  $Adb = (Get-Command adb -ErrorAction SilentlyContinue).Source
  if (-not $Adb) { $Adb = Join-Path $Sdk 'platform-tools\adb.exe' }
  $devs = (& $Adb devices) | Select-String '\tdevice$'
  if (-not $devs) { throw 'Tidak ada device ADB yang berstatus "device". Pastikan USB Debugging aktif dan diizinkan di HP.' }
  & $Adb reverse tcp:3456 tcp:3456
  & $Adb install -r $FinalApk
  & $Adb shell am start -n id.lokalfm.app/.MainActivity
  Write-Host '[ADB] Terpasang dan dijalankan! Gunakan http://127.0.0.1:3456 (USB) atau IP LAN PC.'
}
