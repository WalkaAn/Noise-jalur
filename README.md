# NoiseCut 0.2 — peredam bising real-time + Agen AI

Peredam bising real-time untuk Android (mic → olah → headset). Kotlin murni, tanpa dependensi.
Rancangan lengkap alur kerja & agen: **[docs/ALUR_KERJA.md](docs/ALUR_KERJA.md)**.

## Yang baru di 0.2
- **Delay dipangkas** dari ±160 ms ke ±25–35 ms (olah aplikasi): rate asli HP (48 kHz) agar dapat jalur cepat Android,
  buffer keluar kecil yang membesar sendiri hanya bila tersendat, tumpukan masukan dibuang, tanpa alokasi per blok,
  thread prioritas audio, sumber mic `VOICE_PERFORMANCE`. Jeda tampil di layar.
- **Agen AI** (di HP, tanpa internet): mendengar tiap 0,5 dtk — nyanyian/ucapan/tanpa suara, sunyi/bising tetap/ramai/angin,
  dengung 50/60 Hz, feedback — lalu menyetel rantai olah sendiri, berpindah pelan, dan menuliskan alasannya.
- **6 alur kerja**: Otomatis (Agen), Ucapan/Rapat, Vokal Nyanyi, Bising Tetap, Keramaian/Luar Ruang, Panggung (Anti-feedback).
  Di mode manual, agen memberi saran.
- **Blok baru**: HPF, pembuang dengung listrik, penekan feedback adaptif, pelindung nada vokal (perkiraan bising ditahan saat ada suara bernada).
- Bypass A/B adil (suara asli ditunda sama persis), peringatan headset Bluetooth.

## Pakai
1. Pasang **headset kabel** (Bluetooth menambah 150–300 ms jeda yang tidak bisa dihapus aplikasi).
2. Pilih alur kerja (bawaan: Otomatis), tekan **Mulai**, diam ±¼ detik agar bising awal terpelajari.
3. Baca panel **Agen AI**: apa yang ia dengar, setelan yang ia pilih, dan catatan keputusannya.
4. Kenop Kekuatan & Sisa bising dikalikan ke setelan agen/alur (100% = apa adanya).

## Struktur
- `audio/AudioEngine.kt` — mic → Pipeline → headset, jeda rendah.
- `audio/Pipeline.kt` — rantai olah: HPF → dengung → feedback → peredam spektral, + telinga agen.
- `agent/SceneAnalyzer.kt` — telinga agen (ciri suasana dari suara mentah).
- `agent/NoiseAgent.kt` — otak agen (nilai, timbang, bertindak, lapor).
- `agent/Workflow.kt` — 6 alur kerja + resep dua sumbu (jenis suara × jenis bising).
- `dsp/SpectralGateDenoiser.kt` — peredam spektral berbasis waktu, frame ~10,7 ms di rate apa pun.
- `dsp/FeedbackSuppressor.kt`, `dsp/HumRemover.kt`, `dsp/Biquad.kt`, `dsp/Fft.kt`.
- `dsp/Denoiser.kt` — kontrak; slot untuk mesin jaringan saraf (RNNoise/DeepFilterNet) nanti.

## Uji
`./gradlew test` — 13 uji dengan sinyal buatan (desis, dengung 50 Hz, feedback, nyanyian, ucapan, keramaian).
Kode ini sudah dikompilasi & diuji di lingkungan pembuatnya (bagian DSP/agen), tapi **belum diuji di HP sungguhan**.

## CI (GitHub Actions)
- `.github/workflows/build.yml` — build APK debug otomatis (Gradle 8.9, JDK 17), APK tersedia di Artifacts.
- `.github/workflows/extract.yml` — upload `noisecut.zip` ke root repo, isinya dibuka otomatis
  (folder `.github` tidak ikut diekstrak: file workflow harus diunggah manual sekali lewat git/web).
