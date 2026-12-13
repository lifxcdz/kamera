# KameraIOS

Kamera Android (Kotlin, CameraX, Compose) dengan:

- **Stabilizer video** — 3 mode: Mati / Auto (EIS hardware) / Pro (gyro direkam, bisa distabilkan ulang di Galeri)
- **Stabilizer di Galeri** — buka video Pro → aktifkan "Stabilkan video" → pratinjau langsung → "Simpan hasil stabil"
- **Mode Sinematik** — fokus di satu titik, sisanya blur bokeh; ketuk layar untuk pindah fokus (rack focus halus). Ikut terekam ke video.
- **Liquid Glass** — panel kaca dengan blur frosted live + pembiasan di tepi (GPU), kilap tepi, animasi membal.
- Galeri di dalam aplikasi (foto + video), tanpa keluar ke aplikasi galeri.
- Zoom 0,5× (ultra-wide, bila perangkat mengeksposnya) / 1× / 2×.

## Build

Push ke GitHub → Actions → "Build APK" → unduh artifact `KameraIOS-debug-apk`.
Atau lokal: `gradle assembleDebug` (butuh Android SDK + JDK 17).

## Penyetelan stabilizer galeri

Arah koreksi ada di `GyroStabilizer.kt` (`SIGN_X`, `SIGN_Y`, `SIGN_ROLL`).
Jika video malah makin goyang → balik tanda salah satunya (×-1).
Jika goyang berkurang tapi masih ada "jeda" → pakai slider **Lanjutan → Sinkron (ms)** di penampil.

## Catatan

- Aplikasi dikunci portrait.
- Stabilizer Pro: mode ini mematikan EIS & OIS otomatis supaya data gyro cocok dengan gambar.
- Hasil di Galeri di-zoom ±12% agar tepi tidak terlihat.
