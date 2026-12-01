# Rancangan Alur Kerja & Agen AI — NoiseCut 0.2

Dokumen ini memetakan apa yang dibahas soal teknologi peredam bising terbaru (2026)
ke dalam NoiseCut: mana yang **sudah dipasang**, mana yang **dirancang tapi menunggu**,
dan mana yang **mustahil di HP** (supaya tidak ada janji palsu).

---

## 1. Peta teknologi → NoiseCut

| Teknologi di pasaran | Prinsipnya | Di NoiseCut |
|---|---|---|
| ANC headphone (Sony, Bose, Apple) | Gelombang lawan fase dari mic di dalam earcup | **Tidak mungkin lewat aplikasi.** ANC butuh jeda < 0,1 ms; jalur mic→aplikasi→headset Android paling cepat ±10–20 ms. Yang bisa: peredaman di mic (di bawah). |
| L-Acoustics Source Intelligence | AI memisahkan vokal dari bocoran PA, gema, penonton, drum (sampai 40 dB, < 8,5 ms), tanpa threshold/ratio | **Arah yang sama, versi ringan:** agen yang menyetel sendiri (tanpa kenop teknis) + pelindung nada vokal. Pemisahan 40 dB butuh jaringan saraf terlatih → lihat §6 slot model. |
| Shure Action Isolator | 5 mode hasil latihan untuk skenario berbeda | **Alur kerja** (6 pilihan, §3) + agen yang memilih mode sendiri. |
| Waves Clarix LB | Satu kenop keseimbangan suara vs bising | **Kenop Kekuatan & Sisa bising** dikalikan ke setelan agen/alur. |
| Shure MXA AI Denoiser/Deverb/AEC | AI untuk ruang rapat | Alur **Ucapan / Rapat**. Deverb & AEC belum (§6). |
| Noise gate klasik | Potong saat di bawah ambang | Diganti peredam spektral: bising dipotong **bersamaan** dengan suara, bukan hanya saat sunyi. |
| Batas model AI ucapan | Model ucapan menganggap musik/nada sebagai bising | Diantisipasi: **pelindung nada** + perkiraan bising **ditahan** selama ada suara bernada. |

---

## 2. Rantai olah (sinyal)

```
             ┌──────────────────────── suara mentah ───────────────────────┐
             │                                                             ▼
 mic ──► HPF ──► buang dengung 50/60 Hz ──► notch feedback ──► peredam spektral ──► headset
 (rate asli HP)  (notch Q30, s/d 5 harmonik)  (s/d 6 notch, Q12)   (STFT 512 @48k)
             │                                                             ▲
             └─► TELINGA AGEN (SceneAnalyzer) ─► OTAK AGEN (NoiseAgent) ───┘
                  baca tiap ±5 ms, rangkum tiap 0,5 dtk    setel semua blok di atas
```

- Telinga membaca suara **mentah**, jadi keputusan tidak goyah oleh hasil olahannya sendiri
  (misal: dengung yang sudah dibuang tidak membuat agen mengira dengungnya hilang).
- **Bypass** tetap menjalankan semuanya dan mengeluarkan suara asli yang ditunda sama persis
  → perbandingan A/B adil dan agen tetap belajar.

### Anggaran jeda (48 kHz)

| Bagian | Versi lama (16 kHz) | Versi 0.2 |
|---|---|---|
| Frame DSP | 512 sampel = 32 ms | 512 sampel = **10,7 ms** |
| Buffer keluar | ±2048 sampel = 128 ms, selalu penuh | hop + 1 burst ≈ **9–12 ms**, naik per burst hanya bila underrun |
| Resampling Android (bukan rate asli) | ya, dan kehilangan jalur cepat | **tidak** |
| Tumpukan masukan setelah HP tersendat | menumpuk selamanya | **dibuang**, jeda kembali pendek |
| Jeda GC (alokasi tiap blok) | ya | tidak ada alokasi |
| **Total olah aplikasi** | ±160 ms + | **±25–35 ms** (+ jeda mic/DAC bawaan HP) |

Angka sebenarnya tampil di layar: “Perkiraan jeda olah”.
**Headset Bluetooth menambah 150–300 ms** — aplikasi menampilkan peringatan bila terdeteksi.

---

## 3. Enam alur kerja

| Alur | Untuk | HPF | Kekuatan | Sisa | Perkiraan bising | Gain menutup | Khusus |
|---|---|---|---|---|---|---|---|
| **Otomatis (Agen AI)** | semua; agen memilih | 60–160 | 0,6–1,4 | 0,08–0,25 | menyesuaikan | menyesuaikan | anti-feedback siaga |
| **Ucapan / Rapat** | bicara, telepon, rekaman suara | 90 Hz | 1,43 | 0,08 | naik 0,6 dB/dtk | 35 ms | — |
| **Vokal Nyanyi** | mic nyanyi | 70 Hz | 1,04 | 0,15 | naik ≤ 0,5 dB/dtk | 80 ms (ekor dijaga) | pelindung nada |
| **Bising Tetap** | kipas, AC, genset | 70 Hz | 1,30 | 0,08 | naik 0,6 dB/dtk | 60 ms | buang dengung 50 Hz |
| **Keramaian / Luar Ruang** | orang ramai, jalan, angin | 90 Hz | 1,10 | 0,15 | naik 3 dB/dtk (mengejar) | 35 ms | — |
| **Panggung (Anti-feedback)** | mic dekat speaker | 60 Hz | 0,60 | 0,25 | naik ≤ 0,5 dB/dtk | 80 ms | penekan feedback + pelindung nada |

Semua alur dibangun dari **resep dua sumbu** (`Recipes.compose`): jenis suara × jenis bising.
Agen memakai resep yang sama, jadi perilaku manual dan otomatis selalu konsisten.

---

## 4. Agen AI: siklus kerja

```
 DENGAR ──► NILAI ──► TIMBANG ──► BERTINDAK ──► LAPOR
 (ciri)    (2 sumbu)  (histeresis) (resep)      (alasan di layar)
   ▲                                               │
   └──────────────────── tiap 0,5 detik ───────────┘
```

### Ciri yang didengar (SceneAnalyzer)

| Ciri | Cara baca | Dipakai untuk |
|---|---|---|
| Lantai bising | persentil 10% level, frame tanpa nada, ingatan 3 dtk | sunyi vs bising |
| Naik-turun bising | median & MAD level blok 21 ms yang jauh dari suara + pergeseran antar jendela | tetap vs ramai |
| Bernada / tidak | korelasi diri ternormalisasi (NCCF) di sinyal 12 kHz, 70–1000 Hz | ada vokal atau tidak |
| Panjang frasa bernada | rata-rata durasi rangkaian bernada | **nyanyi (≥ 0,4 dtk) vs bicara** |
| Luncuran nada | rata-rata perubahan semitone per 20 ms | penguat nyanyi vs bicara |
| Dengung 50/60 Hz | Goertzel 1 detik di 50/100/150 & 60/120/180 Hz vs tetangganya | nyalakan notch dengung, pilih 50/60 sendiri |
| Bas / angin | porsi energi < 150 Hz | HPF 160 Hz |
| Feedback | satu nada menonjol (> 30 dB di atas median), menetap 0,25 dtk, tanpa harmonik | pasang notch |
| Hentakan | lonjakan > 12 dB antar frame tanpa nada | info |

### Aturan keputusan

**Jenis suara:** bernada < 8% → tanpa suara; frasa ≥ 0,4 dtk (atau bernada > 50% dengan luncuran kecil) → **nyanyian**; selain itu → **ucapan**.
Saat penyanyi menarik napas, pelindung **dipegang 8 detik** (ucapan 4 detik), supaya tidak buka-tutup tiap jeda bait.

**Jenis bising:** lantai < −62 dBFS → sunyi; bas > 55% & naik-turun > 3 dB → angin; naik-turun < 3 dB → tetap; selain itu → ramai.
Bila jeda terlalu pendek untuk menilai (orang bicara terus), agen **memegang penilaian terakhir**.

**Dengung:** nyala bila deret harmonik menonjol > 10 dB, padam bila < 5 dB (histeresis).

**Timbang (anti bolak-balik):** perubahan baru dipakai bila terbaca **3× berturut-turut (1,5 dtk)** dan sudah lewat **3–4 dtk** sejak perubahan terakhir di sumbu itu.
Kekuatan & sisa bising bergeser **lembut ±0,5 dtk** — tidak ada loncatan, tidak ada saklar mendadak.

**Mode manual:** agen tetap mendengar dan menuliskan **saran** (“Saran agen: Vokal Nyanyi”) tanpa mengubah apa pun.

### Penahan perkiraan bising (penting untuk vokal)
Selama telinga agen mendengar suara bernada, perkiraan bising **hanya boleh turun, tidak boleh naik**.
Tanpa ini, nada yang ditahan panjang perlahan “dipelajari” sebagai bising lalu dikikis.
Uji: nada ditahan 10 detik dengan kecepatan belajar 3 dB/dtk → tanpa penahan turun 8 dB, dengan penahan utuh.

---

## 5. Hasil uji (sinyal buatan, `./gradlew test`)

| Uji | Hasil |
|---|---|
| Desis rata diredam | lulus (> 6 dB) |
| Jeda DSP di 48 kHz | 10,7 ms |
| Nada ditahan, penahan bising | −29,6 dB tanpa vs −21,8 dB dengan (utuh) |
| Vokal Nyanyi lewat rantai penuh | nada turun 0,0–0,1 dB setelah 12 dtk |
| Bypass | suara asli tertunda tepat 1 hop |
| Feedback 2,5 kHz tumbuh | notch di 2496 Hz |
| Vokal bernada (banyak harmonik) | tidak dikira feedback |
| Dengung 50 Hz + desis | agen: dengung 50 Hz dibuang, bising tetap |
| Sunyi | agen: sunyi |
| Nyanyian (frasa 1,6 dtk + vibrato) | agen: nyanyian, pelindung nada ON, bising tetap |
| Ucapan (suku kata 0,15 dtk) | agen: ucapan, bising tetap |
| Bising naik-turun | agen: ramai |
| Mode manual | agen menulis saran |

Beban hitung: ±1,5% satu inti PC (perkiraan 10–15% satu inti HP kelas menengah).
**Belum diuji di HP sungguhan** — uji lapangan berikutnya yang menentukan angka akhir.

---

## 6. Yang dirancang tapi belum dipasang

| Rancangan | Kenapa belum | Jalan masuk |
|---|---|---|
| **Model jaringan saraf** (RNNoise, DeepFilterNet, TFLite) — pemisahan vokal ala Source Intelligence | butuh file model terlatih + pustaka native; tidak bisa diunduh dari lingkungan pembuat | implementasikan `Denoiser`, pasang di `Pipeline` menggantikan/di samping `SpectralGateDenoiser`. Agen tetap memilih kapan & seberapa kuat. |
| Deverb (pengurang gema ruangan) | perlu perkiraan ekor gema per bin | blok baru setelah peredam, dikendalikan agen saat “ruang bergema” terdeteksi |
| AEC (peredam gema balik speaker) | butuh sinyal referensi speaker | relevan bila nanti ada jalur musik/karaoke |
| Foreground service (jalan saat layar mati) | belum diminta | — |
| Rekam hasil & simpan preset | belum diminta | bisa meniru pola DbxComp |
| Catatan agen per penyanyi (ingatan jangka panjang) | perlu data lapangan dulu | simpan statistik frasa & lantai bising per nama |

---

## 7. Titik penyelaras (edit bila uji lapangan menuntut)

- `agent/NoiseAgent.kt` → ambang keputusan (0,08 bernada; 0,4 dtk frasa; −62 dBFS sunyi; 3 dB naik-turun; 10/5 dB dengung), `confirm` dan `dwell`.
- `agent/Workflow.kt` → `Recipes.compose`: angka tiap alur.
- `dsp/SpectralGateDenoiser.kt` → `bias` (1,6), perataan antar-bin.
- `dsp/FeedbackSuppressor.kt` → syarat feedback (30/15/25 dB, 0,25 dtk), lebar notch (Q12), lepas setelah 45 dtk.
- `audio/AudioEngine.kt` → urutan sumber mic (VOICE_PERFORMANCE → UNPROCESSED → MIC).
