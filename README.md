# LokalFM

Platform musik pribadi dengan dua klien dalam satu repositori: aplikasi web lokal untuk PC Windows (dengan sinkronisasi aplikasi aktif) dan aplikasi Android native berinti Rust yang bisa dipakai langsung tanpa menjalankan server lokal.

## Unduh Aplikasi Android

Tidak perlu mengirim file `.apk` mentah lewat chat. Unduh rilis terbaru lewat salah satu tautan berikut:

- Halaman unduh dan kode QR (GitHub Pages): https://growthtobetter.github.io/music/
- Rilis langsung (GitHub Releases): https://github.com/GrowthToBetter/music/releases/latest

Persyaratan Android: Android 7.0 (API 24) atau lebih baru, arsitektur `arm64-v8a` atau `x86_64`.

## Dua Mode Penggunaan

| Komponen | Lokasi | Cara Kerja |
| :--- | :--- | :--- |
| Aplikasi Android Native + Rust | `android-rust/` | Berjalan mandiri tanpa WebView dan tanpa server PC. Pencarian lagu, profil artis, album, dan pemutaran audio-only HLS dilakukan langsung dari HP, dengan mesin antrean dan algoritma selera di Rust (`liblokalfm_core.so`). |
| Aplikasi Web PC + Windows Bridge | `server/` dan `public/` | Server Express lokal di port `3456` dengan streaming RAM-only via `yt-dlp`, pemantau jendela aktif Windows (`server/win_watcher.py`), dan antarmuka responsif bergaya SyncFM/Spotify. |

Kedua klien dapat berbagi satu database PostgreSQL (schema `music`) untuk sinkronisasi akun, playlist, lagu tersukai, riwayat putar, dan kebiasaan pencarian.

## Fitur Utama

### Aplikasi Android (Native Java + Rust JNI)

- **Tanpa WebView dan tanpa file MP3 lokal**: fokus pada pencarian dan pemutaran katalog musik langsung.
- **Smart Shuffle AI (rolling batch 10 lagu)**: mesin Rust menjaga 10 lagu di antrean berikutnya. Saat 1 lagu diputar atau dihapus, sistem memilih 1 lagu baru berdasarkan lagu yang sedang diputar, lagu terakhir, riwayat dengar, dan kata kunci pencarian, sambil menurunkan frekuensi genre yang jarang diputar. Mematikan lalu menyalakan fitur ini akan merombak antrean dengan acakan baru.
- **Mode Offline untuk Playlist dan Album**: unduh segmen audio playlist atau album ke penyimpanan privat aplikasi agar tetap bisa diputar tanpa koneksi internet.
- **Eksplorasi Artis dan Album**: cari artis langsung dari tab Pencarian, buka halaman profil artis, lihat daftar lagu populer serta album, lalu putar penuh.
- **Preload Lagu Berikutnya dan Pemulihan Stall**: 2 tahap preload sebelum lagu saat ini berakhir, ditambah stall watchdog 3,5 detik agar perpindahan lagu tidak tersangkut.
- **Gestur Sentuh dan Bottom Sheet Gelap**: geser kiri/kanan pada baris lagu untuk antrean atau hapus dari playlist, tahan-geser untuk ubah urutan antrean, geser mini player untuk pindah lagu, dan panel aksi bawah kustom (termasuk buat dan hapus playlist).
- **Multi-Akun dan Isolasi Data**: registrasi/login berbasis PBKDF2-HMAC-SHA256 dengan cache sesi lokal sehingga playlist dan riwayat tiap pengguna tidak tercampur.
- **Cek Update In-App**: tombol pengecekan rilis terbaru langsung dari GitHub Releases di menu Akun dan Pengaturan.

### Aplikasi Web PC (Node.js + Windows Watcher)

- **Integrasi Jendela Aktif Windows**: mendeteksi aplikasi yang sedang fokus di Windows (misalnya editor kode atau game) lewat `server/win_watcher.py` untuk aturan otomasi musik.
- **Streaming Tanpa Menumpuk Cache Lokal**: metadata dan playlist disimpan di PostgreSQL (`schema=music`), sedangkan aliran audio diproses langsung tanpa memenuhi penyimpanan komputer.
- **Pencarian, Filter Tahun, Tren, Sleep Timer, dan Antrean**: mendukung pencarian langsung, urutan tren, filter rentang tahun, timer tidur, serta pemutaran latar belakang di peramban HP.

## Struktur Repositori

```text
.
|-- android-rust/
|   |-- android-app/          # Sumber Java native, layout XML, manifest, custom Canvas icons
|   |-- rust-core/            # Crate Rust: mesin antrean, Smart Shuffle AI, scoring selera, JNI
|   |-- build-apk.ps1         # Build APK debug untuk pengujian lokal (ADB)
|   `-- build-release.ps1     # Build APK rilis bertanda tangan (aman untuk publik secara default)
|-- docs/
|   |-- index.html            # Halaman unduh dan QR untuk GitHub Pages
|   `-- version.json          # Fallback metadata versi terbaru
|-- public/                   # Frontend web (HTML, CSS, JS, PWA manifest, service worker)
|-- server/                   # Backend Node.js Express, scraper, PostgreSQL adapter, win_watcher.py
|-- DESIGN.md                 # Panduan palet warna, tipografi, dan tata letak
|-- .env.example              # Templat variabel lingkungan
`-- package.json
```

## Menjalankan Versi Web PC

Prasyarat: Node.js 18+, Python 3 (opsional untuk `win_watcher.py`), `yt-dlp.exe` di folder `bin/` (tidak disertakan di repositori), dan database PostgreSQL dengan schema `music`.

1. Pasang dependensi:

```powershell
npm install
```

2. Salin `.env.example` menjadi `.env`, lalu isi `DATABASE_URL` dan `DIRECT_URL`:

```powershell
Copy-Item .env.example .env
```

3. Letakkan `yt-dlp.exe` di `bin\yt-dlp.exe` (unduh dari rilis resmi yt-dlp).
4. Jalankan server:

```powershell
npm start
```

Buka `http://localhost:3456` di peramban.

## Membangun Aplikasi Android dari Sumber

Prasyarat: JDK 11+, Android SDK (Build-Tools 35.0.0 dan Platform API 35), serta Rust + Android NDK jika ingin mengompilasi ulang library `liblokalfm_core.so`.

### Build Rilis Publik (Tanpa Kredensial Database)

Secara default, `build-release.ps1` mengosongkan `BuildSecrets.SUPABASE_DATABASE_URL` agar kredensial database pribadi tidak pernah ikut masuk ke APK publik:

```powershell
powershell -ExecutionPolicy Bypass -File .\android-rust\build-release.ps1 -VersionName 1.0.0 -VersionCode 10
```

Hasil build tersimpan di `android-rust\build\lokalfm-v1.0.0.apk` (bertanda tangan dengan keystore lokal di `android-rust\release\`, yang otomatis diabaikan oleh `.gitignore`).

### Build Pribadi (Menyertakan `.env` Lokal)

Hanya untuk pemasangan pribadi di HP sendiri (jangan unggah APK hasil opsi ini ke repositori atau rilis publik):

```powershell
powershell -ExecutionPolicy Bypass -File .\android-rust\build-release.ps1 -VersionName 1.0.0 -VersionCode 10 -IncludeLocalEnv
```

Untuk build debug cepat dengan pemasangan langsung lewat ADB:

```powershell
powershell -ExecutionPolicy Bypass -File .\android-rust\build-apk.ps1 -SkipRust -Install
```

## Catatan Keamanan

- File `.env`, `BuildSecrets.java`, `android-rust/release/`, `*.jks`, dan `*.keystore` selalu diabaikan oleh `.gitignore`.
- APK publik yang diunggah ke GitHub Releases tidak memuat URL atau kata sandi database. Fitur pencarian, artis, album, antrean, dan pemutaran musik tetap berjalan mandiri, sementara sinkronisasi akun/playlist opsional dapat dikonfigurasi dengan database PostgreSQL milik sendiri.
- Simpan file keystore rilis (`android-rust/release/lokalfm-release.jks`) di tempat aman di luar Git agar pembaruan versi berikutnya dapat dipasang menimpa versi lama tanpa perlu hapus instalan.

## Rilis Versi Baru ke GitHub

1. Naikkan `-VersionName` dan `-VersionCode` saat menjalankan `build-release.ps1`.
2. Commit pembaruan kode dan `docs/version.json`, lalu push ke branch `main`.
3. Buka tab **Releases** di GitHub, buat tag baru (misalnya `v1.0.0`), unggah file `lokalfm-v1.0.0.apk`, lalu publikasikan.
4. Aktifkan **Settings > Pages > Deploy from a branch** (`main`, folder `/docs`). Halaman unduh dan kode QR di `https://growthtobetter.github.io/music/` akan mengambil rilis terbaru secara otomatis lewat GitHub API.
