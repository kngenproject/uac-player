# Changelog

Semua perubahan penting pada **UAC Player** dicatat dalam file ini.

## [2.0.0] - 2026-12-23
### Added
- **Poweramp-Inspired Deck & Workspace**: Navigasi 3-tab (`DECK`, `EQ / TONE`, `LIBRARY`) dengan *Persistent Transport & Wavebar Dock*.
- **Spinning Vinyl & Embedded Cover Art**: Ekstraksi *album art*, *artist*, dan *album* secara asinkron dengan piringan vinyl berputar halus saat audio aktif.
- **64-Bar Poweramp Wavebar Seekbar**: Bilah progres berbentuk gelombang audio interaktif dengan *touch scrubbing* presisi.
- **Native C++ 64-Bit Floating-Point DSP**:
  - **10-Band Biquad Equalizer** (`31 Hz` – `16 kHz`, ±15 dB).
  - **Rotary Knobs** untuk **BASS** (*Low Shelf* 105 Hz), **TREBLE** (*High Shelf* 8.5 kHz), dan **PREAMP** (ketuk 2x untuk reset `0.0 dB`).
  - **Soft-Knee Limiter** untuk mencegah distorsi *clipping* saat *boost* EQ tinggi.
  - **Preset EQ**: `FLAT`, `BASS+`, `V-SHAPE`, `VOCAL`, `TREBLE`, dan `WARM`.
- **3-Mode Real-Time Visualizer**: Ketuk layar visualizer untuk beralih antara **Neon RTA Spectrum (16-Band)**, **Dual Analog VU Meter**, dan **Live PCM Oscilloscope**.
- **Notifikasi Media Dinamis**: Menampilkan judul lagu, codec, sample rate, dan status bit-depth secara langsung pada *Foreground Service*.

### Changed
- **Auto Bit-Perfect Bypass**: Saat `EQ` dimatikan (`OFF`), jalur pemrosesan DSP dilewati sepenuhnya (*pure integer pass-through*) sehingga sinyal audio tetap 100% *bit-perfect* ke USB DAC.
- **GitHub Actions Release Pipeline**: Otomatis membangun APK Debug & Release tertandatangani, membuat file `SHA256SUMS.txt`, dan memublikasikan ke **GitHub Releases**.

## [1.2.0] - 2026-12-21
### Added
- Dual Analog VU Meter & 16-Band Goertzel Spectrum Analyzer di C++.
- Pemindaian multi-folder SAF (*Storage Access Framework*) dan pengelompokan lagu per folder (*collapsible*).
- Penyatuan `uac.keystore` agar pembaruan APK dapat diinstal langsung tanpa menghapus versi lama.

## [1.0.0] - 2026-12-20
### Added
- Rilis perdana pemutar audio USB DAC eksklusif berbasis `libusb` *isochronous transfer* (UAC1 & UAC2).
- Dukungan pemutaran *bit-perfect* 16-bit, 24-bit, dan 32-bit serta kontrol volume perangkat keras (*UAC Hardware Volume*).
