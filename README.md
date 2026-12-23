# UAC Player — Direct Bit-Perfect USB DAC Audio Player

<p align="center">
  <strong>Pemutar Audio Hi-Res USB DAC Eksklusif untuk Android berbasis Native C++ <code>libusb</code></strong><br>
  <em>Zero Android Mixer Resampling • 16/24/32-Bit Bit-Perfect • UAC Hardware Volume • 64-Bit Biquad DSP</em>
</p>

---

## Ringkasan

**UAC Player** adalah pemutar musik Android ringan tanpa dependensi pihak ketiga yang berat, dirancang untuk mengirimkan aliran PCM langsung ke **USB DAC / Dongle DAC eksternal** melalui transfer *isochronous* `libusb` secara eksklusif—melewati *Android AudioFlinger / OS Mixer* sepenuhnya.

---

## Fitur Utama

### 1. Mesin Audio Native C++ (`usbaudio.cpp`)
- **Exclusive USB Audio Access**: Mengklaim antarmuka USB Audio Class (UAC 1.0 & UAC 2.0) secara langsung dan mengunci *hardware clock* DAC sesuai *sample rate* asli file (`44.1 kHz` hingga `384 kHz`).
- **Bit-Perfect Integer Path**: Mendukung output **16-bit**, **24-bit** (packed 3-byte & 32-bit slot), dan **32-bit** tanpa perubahan *bit* saat `EQ: OFF` dan volume `100%` (atau saat menggunakan *Hardware Volume*).
- **Native UAC Hardware Volume**: Mendeteksi *Feature Unit* pada DAC secara otomatis untuk mengatur volume langsung pada chip DAC tanpa menurunkan resolusi bit digital.
- **High-Priority Isochronous Ring Buffer**: *Thread* audio real-time (`nice -19` / `URGENT_AUDIO`) dengan ring buffer anti-putus (*zero-dropout*).

### 2. DSP 64-Bit & Equalizer Bergaya Poweramp
- **10-Band Peaking Biquad EQ**: `31 Hz`, `62 Hz`, `125 Hz`, `250 Hz`, `500 Hz`, `1 kHz`, `2 kHz`, `4 kHz`, `8 kHz`, dan `16 kHz` (±15 dB).
- **Rotary Tone Knobs**: Kenop putar interaktif untuk **BASS**, **TREBLE**, dan **PREAMP** (ketuk 2x pada kenop untuk mengembalikan ke `0.0 dB`).
- **Soft-Knee Limiter**: Perlindungan otomatis di atas `-0.7 dB FS` mencegah distorsi *clipping* saat menaikkan frekuensi bass/treble.
- **Auto Bit-Perfect Bypass**: Mematikan tombol `EQ` akan memutus jalur DSP secara instan agar sinyal kembali murni *bit-perfect*.

### 3. Antarmuka & Visualisasi Real-Time
- **Spinning Vinyl Deck**: Menampilkan *embedded album art* dan metadata lagu dengan piringan hitam berputar mulus.
- **3-Mode Live Visualizer** *(ketuk area visualizer untuk mengganti mode)*:
  1. **Neon RTA Spectrum**: Analisis spektrum 16-band berbasis algoritma *Goertzel* di C++.
  2. **Dual Analog VU Meter**: Jarum VU stereo L/R dengan kalibrasi dBFS dan *ballistic damping*.
  3. **Live PCM Oscilloscope**: Gelombang sinyal PCM stereo secara real-time.
- **Poweramp Wavebar Seekbar**: Bilah progres 64-bar dengan *touch scrubbing* yang responsif.
- **Multi-Folder SAF Library**: Pemindaian rekursif berbagai folder musik dengan pengelompokan direktori dan pencarian instan.

---

## Arsitektur Aliran Sinyal

```text
[File Audio: FLAC / WAV / ALAC / MP3 / OPUS / AAC]
                      │
                      ▼
       MediaExtractor + MediaCodec (PCM 16/24/32/Float)
                      │
                      ▼
     ┌───────────────────────────────────────┐
     │        Native C++ DSP (usbaudio.cpp)  │
     │  • EQ OFF ──► Pure Bit-Perfect Bypass │
     │  • EQ ON  ──► 64-bit Biquad + Limiter │
     └───────────────────────────────────────┘
                      │
                      ▼
        Lock-Free / Mutex Isochronous Ring Buffer
                      │
                      ▼
    libusb Isochronous Transfers ──► USB DAC Hardware

Persyaratan Perangkat
​OS: Android 7.0 (API 24) atau lebih baru (direkomendasikan Android 10+).
​Hardware: Smartphone dengan dukungan USB OTG / USB Host dan USB Audio Class 1.0 / 2.0 DAC.
​Format Audio: FLAC, WAV, ALAC, AIFF, MP3, AAC/M4A, OGG, OPUS, WMA.
Cara Build dari Source
​Proyek ini dapat dikompilasi langsung menggunakan Gradle (di Termux maupun PC) atau otomatis melalui GitHub Actions:
git clone [https://github.com/kngenproject/uac-player.git](https://github.com/kngenproject/uac-player.git)
cd uac-player
git clone --depth 1 --branch v1.0.27 [https://github.com/libusb/libusb](https://github.com/libusb/libusb) app/src/main/cpp/libusb
./gradlew assembleRelease

Hasil APK akan tersedia di:
​app/build/outputs/apk/release/app-release.apk
​app/build/outputs/apk/debug/app-debug.apk
​Lisensi
​Dirilis untuk penggunaan pribadi dan pengembangan audio terbuka oleh kngenproject.
