param(
  [string]$VersionName = '1.0.0',
  [int]$VersionCode = 10,
  [switch]$IncludeLocalEnv,
  [switch]$RebuildRust
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $Root
$RustDir = Join-Path $Root 'rust-core'
$AppDir = Join-Path $Root 'android-app'
$BuildDir = Join-Path $Root 'build'
$ReleaseDir = Join-Path $Root 'release'
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }

$BuildTools = Join-Path $Sdk 'build-tools\35.0.0'
$AndroidJar = Join-Path $Sdk 'platforms\android-35\android.jar'
$Aapt2 = Join-Path $BuildTools 'aapt2.exe'
$D8 = Join-Path $BuildTools 'd8.bat'
$ZipAlign = Join-Path $BuildTools 'zipalign.exe'
$ApkSigner = Join-Path $BuildTools 'apksigner.bat'

if (-not (Test-Path $AndroidJar)) { throw "android.jar tidak ditemukan di $AndroidJar" }

# 0. Sinkronkan versionCode & versionName di AndroidManifest.xml
$ManifestPath = Join-Path $AppDir 'AndroidManifest.xml'
$manifestText = Get-Content $ManifestPath -Raw
$manifestText = [regex]::Replace($manifestText, 'android:versionCode="\d+"', "android:versionCode=`"$VersionCode`"")
$manifestText = [regex]::Replace($manifestText, 'android:versionName="[^"]+"', "android:versionName=`"$VersionName`"")
[System.IO.File]::WriteAllText($ManifestPath, $manifestText, [System.Text.UTF8Encoding]::new($false))

# Bersihkan direktori kerja sementara
foreach ($cleanDir in @("$BuildDir\gen", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat", "$BuildDir\apk_stage")) {
  if (Test-Path $cleanDir) { Remove-Item -Recurse -Force $cleanDir }
}
New-Item -ItemType Directory -Force -Path "$BuildDir\gen\id\lokalfm\app", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat", "$BuildDir\apk_stage", $ReleaseDir | Out-Null

# 1. BuildSecrets.java: kosong secara default agar aman untuk GitHub Releases publik
$DbUrl = ''
if ($IncludeLocalEnv) {
  $EnvFile = Join-Path $RepoRoot '.env'
  if (Test-Path $EnvFile) {
    $envText = Get-Content $EnvFile -Raw
    if ($envText -match '(?m)^DATABASE_URL="?([^"\r\n]+)"?') {
      $DbUrl = $Matches[1]
    }
  }
  Write-Warning "Mode -IncludeLocalEnv aktif: APK ini berisi DATABASE_URL pribadi. JANGAN unggah ke GitHub Releases publik!"
} else {
  Write-Host "[Release] Build publik aman: SUPABASE_DATABASE_URL dikosongkan."
}

$escapedDb = $DbUrl.Replace('\', '\\').Replace('"', '\"')
$secretsJava = @"
package id.lokalfm.app;

public final class BuildSecrets {
    public static final String SUPABASE_DATABASE_URL = "$escapedDb";
}
"@
[System.IO.File]::WriteAllText("$BuildDir\gen\id\lokalfm\app\BuildSecrets.java", $secretsJava, [System.Text.UTF8Encoding]::new($false))

# 2. Siapkan library native Rust (.so): kompilasi ulang jika -RebuildRust, atau ambil dari APK yang sudah ada
$NativeAbis = @()
if ($RebuildRust) {
  $NdkDir = $env:ANDROID_NDK_HOME
  if (-not $NdkDir -and (Test-Path "$Sdk\ndk")) {
    $latest = Get-ChildItem "$Sdk\ndk" -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if ($latest) { $NdkDir = $latest.FullName }
  }
  if (-not $NdkDir -or -not (Test-Path $NdkDir)) { throw "Android NDK tidak ditemukan untuk -RebuildRust" }
  $Prebuilt = Join-Path $NdkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin'
  $Targets = @(
    @{ Rust = 'aarch64-linux-android'; Abi = 'arm64-v8a'; Linker = (Join-Path $Prebuilt 'aarch64-linux-android24-clang.cmd') },
    @{ Rust = 'x86_64-linux-android'; Abi = 'x86_64'; Linker = (Join-Path $Prebuilt 'x86_64-linux-android24-clang.cmd') }
  )
  Push-Location $RustDir
  try {
    foreach ($t in $Targets) {
      $envVar = "CARGO_TARGET_" + ($t.Rust.ToUpper() -replace '-', '_') + "_LINKER"
      Set-Item -Path "env:$envVar" -Value $t.Linker
      Write-Host "[Rust] Building $($t.Rust) -> $($t.Abi)..."
      & cargo build --release --target $t.Rust
      if ($LASTEXITCODE -ne 0) { throw "Cargo build gagal untuk $($t.Rust)" }
      $soSrc = Join-Path $RustDir "target\$($t.Rust)\release\liblokalfm_core.so"
      $soDstDir = Join-Path $BuildDir "apk_stage\lib\$($t.Abi)"
      New-Item -ItemType Directory -Force -Path $soDstDir | Out-Null
      Copy-Item -Force $soSrc (Join-Path $soDstDir 'liblokalfm_core.so')
      $NativeAbis += $t.Abi
    }
  } finally {
    Pop-Location
  }
} else {
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $SourceApk = $null
  $candidates = @(
    (Join-Path $BuildDir 'lokalfm-debug.apk')
  ) + @(Get-ChildItem $BuildDir -Filter 'lokalfm-v*.apk' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | ForEach-Object { $_.FullName })
  foreach ($c in $candidates) {
    if ($c -and (Test-Path $c)) { $SourceApk = $c; break }
  }
  if (-not $SourceApk) { throw "Tidak ditemukan APK sumber untuk mengekstrak liblokalfm_core.so. Jalankan dengan -RebuildRust." }
  Write-Host "[Rust] Menggunakan liblokalfm_core.so terkompilasi dari $(Split-Path -Leaf $SourceApk)..."
  $zip = [System.IO.Compression.ZipFile]::OpenRead($SourceApk)
  try {
    foreach ($entry in ($zip.Entries | Where-Object { $_.FullName -like 'lib/*/*.so' })) {
      $outPath = Join-Path "$BuildDir\apk_stage" ($entry.FullName -replace '/', '\')
      New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outPath) | Out-Null
      [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $outPath, $true)
      $abi = ($entry.FullName -split '/')[1]
      if ($NativeAbis -notcontains $abi) { $NativeAbis += $abi }
    }
  } finally {
    $zip.Dispose()
  }
  if ($NativeAbis.Count -eq 0) { throw "APK sumber tidak memuat library Rust lib/*/*.so" }
}

# 3. Compile Android resources (aapt2)
Write-Host '[Android] Compiling resources (aapt2)...'
& $Aapt2 compile --dir (Join-Path $AppDir 'res') -o "$BuildDir\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile gagal' }

$BaseApk = Join-Path $BuildDir 'base.apk'
& $Aapt2 link `
  -I $AndroidJar `
  --manifest $ManifestPath `
  --java "$BuildDir\gen" `
  -o $BaseApk `
  "$BuildDir\res_flat\res.zip" `
  --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link gagal' }

# 4. Compile Java -> classes.dex (release mode)
Write-Host '[Android] Compiling Java sources (javac -> d8 --release)...'
$JavaFiles = @(Get-ChildItem "$AppDir\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }) +
             @(Get-ChildItem "$BuildDir\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& javac --release 11 -classpath $AndroidJar -d "$BuildDir\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac gagal' }

$ClassFiles = Get-ChildItem "$BuildDir\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $D8 --release --min-api 24 --lib $AndroidJar --output "$BuildDir\dex" $ClassFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 gagal' }

# 5. Package classes.dex + Rust lib/*/*.so
Write-Host '[Android] Packaging release APK...'
Copy-Item -Force $BaseApk "$BuildDir\unaligned.apk"
Copy-Item -Force "$BuildDir\dex\classes.dex" "$BuildDir\apk_stage\classes.dex"
Push-Location "$BuildDir\apk_stage"
try {
  & jar uf "$BuildDir\unaligned.apk" classes.dex lib
  if ($LASTEXITCODE -ne 0) { throw 'jar update APK gagal' }
} finally {
  Pop-Location
}

# 6. Zipalign
$AlignedApk = Join-Path $BuildDir 'lokalfm-aligned.apk'
if (Test-Path $AlignedApk) { Remove-Item -Force $AlignedApk }
& $ZipAlign -f -p 4 "$BuildDir\unaligned.apk" $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'zipalign gagal' }

# 7. Release Keystore (permanen & diabaikan oleh .gitignore)
$KeystorePath = Join-Path $ReleaseDir 'lokalfm-release.jks'
$PropsPath = Join-Path $ReleaseDir 'keystore.properties'
$KeyAlias = 'lokalfm'

if (-not (Test-Path $KeystorePath) -or -not (Test-Path $PropsPath)) {
  $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
  $bytes = New-Object byte[] 18
  $rng.GetBytes($bytes)
  $pass = ([Convert]::ToBase64String($bytes) -replace '[^a-zA-Z0-9]', 'A')
  Write-Host "[Sign] Membuat release keystore baru di $KeystorePath..."
  & keytool -genkeypair -v -keystore $KeystorePath -storetype PKCS12 -storepass $pass -alias $KeyAlias -keypass $pass -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=LokalFM Release,O=GrowthToBetter,C=ID" | Out-Null
  if ($LASTEXITCODE -ne 0) { throw 'keytool gagal membuat keystore rilis' }
  $propsContent = "storeFile=lokalfm-release.jks`nkeyAlias=$KeyAlias`nstorePassword=$pass`nkeyPassword=$pass`n"
  [System.IO.File]::WriteAllText($PropsPath, $propsContent, [System.Text.UTF8Encoding]::new($false))
}

$props = @{}
foreach ($line in (Get-Content $PropsPath)) {
  if ($line -match '^([^=]+)=(.*)$') { $props[$Matches[1].Trim()] = $Matches[2].Trim() }
}

$ApkFileName = if ($IncludeLocalEnv) { "lokalfm-v$VersionName-personal-DO-NOT-UPLOAD.apk" } else { "lokalfm-v$VersionName.apk" }
$FinalApk = Join-Path $BuildDir $ApkFileName
if (Test-Path $FinalApk) { Remove-Item -Force $FinalApk }

& $ApkSigner sign `
  --ks $KeystorePath `
  --ks-key-alias $props['keyAlias'] `
  --ks-pass "pass:$($props['storePassword'])" `
  --key-pass "pass:$($props['keyPassword'])" `
  --out $FinalApk `
  $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner sign gagal' }

& $ApkSigner verify --print-certs $FinalApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify gagal' }

$apkBytes = (Get-Item $FinalApk).Length
$apkKB = [Math]::Round($apkBytes / 1024, 1)

# 8. Update docs/version.json untuk build publik
if (-not $IncludeLocalEnv) {
  $VerJsonPath = Join-Path $RepoRoot 'docs\version.json'
  if (Test-Path $VerJsonPath) {
    $vObj = Get-Content $VerJsonPath -Raw | ConvertFrom-Json
    $vObj.version = $VersionName
    $vObj.versionCode = $VersionCode
    $vObj.tag = "v$VersionName"
    $vObj.apkName = $ApkFileName
    $vObj.apkUrl = "https://github.com/GrowthToBetter/music/releases/download/v$VersionName/$ApkFileName"
    $vObj | Add-Member -NotePropertyName sizeBytes -NotePropertyValue $apkBytes -Force
    $jsonOut = $vObj | ConvertTo-Json -Depth 4
    [System.IO.File]::WriteAllText($VerJsonPath, $jsonOut + "`n", [System.Text.UTF8Encoding]::new($false))
  }
}

# 9. Bersihkan file sementara agar hemat penyimpanan
foreach ($tmp in @("$BuildDir\gen", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat", "$BuildDir\apk_stage", $BaseApk, "$BuildDir\unaligned.apk", $AlignedApk, "$FinalApk.idsig")) {
  if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
}

Write-Host "[OK] Release APK siap: $FinalApk ($apkKB KB / $apkBytes B) | ABIs: $($NativeAbis -join ', ') | PublicSafe: $(-not $IncludeLocalEnv)"
