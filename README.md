# Kamera KUKA

Aplikasi kamera untuk Google TV / Android TV. Colok webcam USB ke TV, lalu lihat gambarnya di layar besar, ambil foto, dan rekam video, semuanya dengan remote. Tanpa iklan, akun, atau cloud.

Aplikasi ini berbicara langsung dengan webcam lewat USB (UVC). Karena itu ia tetap jalan di TV yang layanan kamera Android-nya dimatikan pabrik, seperti TV yang dipakai menguji.

> **In short:** a USB webcam (UVC) app for 32-bit capable Google TV devices running Android 13 or later. It talks to the webcam directly, so it works even when the TV has no Android camera service. The interface is in Indonesian. Tested on one TV model only; see [Hasil pengujian](#hasil-pengujian).

![Layar utama dengan tombol Foto, Rekam, Mic, Jendela kecil, HP & Mac, Galeri, Diagnostik, dan Pengaturan](docs/layar-utama.png)

*Semua gambar di halaman ini berasal dari tes otomatis tanpa TV, jadi area kameranya hitam dan angkanya hanya contoh.*

## Daftar isi
- [Fitur](#fitur)
- [TV yang diuji](#tv-yang-diuji)
- [Apakah jalan di TV saya?](#apakah-jalan-di-tv-saya)
- [Pasang](#pasang)
- [Cara pakai](#cara-pakai)
- [Hasil pengujian](#hasil-pengujian)
- [Masalah umum](#masalah-umum)
- [Privasi dan izin](#privasi-dan-izin)
- [Build dari source](#build-dari-source)

## Fitur
- Pratinjau sampai 2K (2560 × 1440) 30 FPS, bila webcam mendukung.
- Foto JPG, serta video MP4 (maksimal 1080p) atau AVI (gambar asli webcam).
- Galeri: lihat foto, putar video MP4, pilih banyak, pindahkan ke flashdisk, dan hapus.
- Jendela kecil di atas aplikasi lain, bisa digeser dan diubah ukurannya dengan remote.
- Cermin, balik, rotasi, kecerahan, kontras, dan mode cahaya kurang.
- HP atau laptop di WiFi yang sama bisa menjadi kamera, mic, atau remote lewat QR.
- Diagnostik: FPS nyata, dugaan masalah daya dan kabel, suhu CPU, RAM, penyimpanan, dan WiFi.
- Mic selalu mati saat aplikasi dibuka.

Belum ada: live streaming, video call, kamera lewat internet, CCTV/IP camera, dan cloud.

## TV yang diuji

| | |
|---|---|
| Model | Coocaa / Skyworth SWTV-25TGL-4K |
| Sistem | Google TV, Android 14, 32-bit |
| Chip | MediaTek MT9676, 4 × Cortex-A55 1,68 GHz, GPU Mali-G52 |
| RAM | sekitar 1,28 GiB yang terbaca Android (kategori *low RAM*) |
| Penyimpanan | kelas 8 GB, partisi data 4 GB |
| Layar | 4K 60 Hz, HDR10, HDR10+, HLG |
| Layanan kamera Android | tidak ada |
| PIP bawaan Android | tidak ada, aplikasi memakai jendela mengambang sendiri |
| Decoder MJPEG hardware | sampai 2048 × 1152, jadi 2K dibuka oleh CPU |
| Encoder H.264 | sampai 1920 × 1088, jadi MP4 maksimal 1080p |

Webcam yang dipakai menguji adalah NYK Nemesis lewat USB 2.0 (MJPEG sampai 2560 × 1440 30 FPS dan 1080p 60 FPS, dengan mic).

## Apakah jalan di TV saya?
Baru satu model TV di atas yang pernah diuji. TV lain mungkin bisa bila memenuhi syarat ini:

- **Android 13 atau lebih baru.** Cek: `adb shell getprop ro.build.version.sdk` harus 33 atau lebih.
- **Bisa menjalankan aplikasi ARM 32-bit.** Cek: `adb shell getprop ro.product.cpu.abilist` harus memuat `armeabi-v7a`. TV atau box khusus 64-bit dan x86 tidak bisa.
- **Port USB dengan mode host.** Cek: `adb shell pm list features` harus memuat `android.hardware.usb.host`.
- **Webcam UVC**, yaitu webcam yang jalan tanpa driver khusus di komputer.

Yang bisa berbeda di TV lain: panas, kelancaran 2K, batas resolusi rekaman, daya port USB, serta tersedianya suhu CPU dan jendela kecil. Mulailah dengan Kualitas **Full HD** dan pantau suhunya.

Kalau mencobanya, silakan buka Issue berisi model TV, versi Android, model webcam, dan isi layar Diagnostik. Jangan sertakan alamat atau QR dari panel HP & Mac, dan periksa foto sebelum mengunggahnya.

## Pasang
Butuh komputer dengan [adb](https://developer.android.com/tools/releases/platform-tools) di WiFi yang sama dengan TV, serta [kamera-kuka-1.6.apk](apk/kamera-kuka-1.6.apk) atau hasil [build sendiri](#build-dari-source). APK di repo ini adalah file yang sama dengan yang diuji di TV. SHA-256:

    2623b3595b84c3ff8a88cc5cf13de8f3d7fb4908274c23601b905499d3da18c2

1. Di TV, buka Setelan > Sistem > Tentang, lalu tekan OK pada nomor build 7 kali untuk membuka Opsi developer. Nama menunya bisa sedikit berbeda.
2. Di Opsi developer, nyalakan **Wireless debugging**, lalu pilih pasangkan dengan kode.
3. Di komputer, pakai alamat dan kode yang tampil di TV. Port untuk `pair` dan `connect` berbeda.

       adb pair ALAMAT_TV:PORT_PAIRING
       adb connect ALAMAT_TV:PORT_KONEKSI
       adb install -r kamera-kuka-1.6.apk

4. Opsional, izin jendela kecil. Di sebagian TV izin ini hanya bisa diberikan lewat adb.

       adb shell appops set id.kuka.kamera SYSTEM_ALERT_WINDOW allow

5. Opsional, izin membaca suhu CPU. Izin DUMP cukup luas karena bisa membaca info diagnostik sistem, tetapi aplikasi ini hanya memakainya untuk suhu ([Heat.java](app/src/main/java/id/kuka/kamera/Heat.java)). Tanpa izin ini suhu tidak tampil, dan peringatan panas berdasarkan suhu CPU tidak bekerja. Fungsi lain tetap jalan.

       adb shell pm grant id.kuka.kamera android.permission.DUMP

6. **Matikan lagi Wireless debugging** setelah selesai.

Untuk mencabut izin suhu, ganti `grant` dengan `revoke`. Untuk menghapus aplikasi: `adb uninstall id.kuka.kamera`.

## Cara pakai

### Mulai
1. Colok webcam ke port USB TV.
2. Buka **Kamera KUKA** dan izinkan kamera, mikrofon, serta akses USB bila diminta.
3. Tekan panah atau OK untuk memunculkan tombol. Tombol sembunyi sendiri setelah 5 detik.

### Foto dan video
- **Foto** mengambil gambar. **Rekam** memulai rekaman, dan **Berhenti** menyimpannya.
- Mic menyala saat merekam lalu mati lagi. Untuk video tanpa suara, pilih "Tanpa suara" di Pengaturan > Sumber mic.
- Untuk rekaman yang lebih mulus, pilih Pengaturan > Kualitas > **Full HD**.
- Hasilnya ada di `DCIM/Kamera KUKA/Foto` dan `DCIM/Kamera KUKA/Video`. Tujuan lain dipilih di Pengaturan > Simpan ke.

### Pintasan

| Tombol keyboard | Fungsi |
|---|---|
| F | Foto |
| R | Mulai atau berhenti merekam |
| M | Mic nyala atau mati |
| P | Jendela kecil |
| Menu | Pengaturan |
| Kembali | Tutup panel atau sembunyikan tombol |

Mouse dan layar sentuh juga bisa dipakai.

### Pengaturan
Panah kiri dan kanan mengubah nilai, OK membuka daftar pilihan. Semua pilihan tersimpan.

| Kualitas | Perilaku |
|---|---|
| 2K, tanya sebelum turun (bawaan) | Paling tajam dan paling panas. Resolusi tidak diturunkan karena beban tanpa bertanya |
| Auto, menyesuaikan | Turun dan naik sendiri mengikuti kemampuan TV |
| Full HD, lebih adem | 1080p lewat chip video |
| Ringan | 720p, atau ukuran terdekat yang tersedia |

![Panel Pengaturan](docs/layar-pengaturan.png)

Di mode bawaan, peringatan muncul saat CPU mencapai 90 °C, RAM hampir penuh, webcam lepas berulang, atau gambar tersendat. OK menurunkan ke Full HD sampai aplikasi ditutup. Kalau ditolak atau didiamkan 30 detik, gambar tetap 2K dan baru ditanya lagi 10 menit kemudian. Angka 90 °C adalah perkiraan, bukan batas resmi dari pabrik.

![Peringatan suhu dengan pilihan Turunkan ke Full HD dan Tetap 2K](docs/layar-peringatan.png)

### Galeri
- OK pada foto atau video membukanya. File AVI tidak bisa diputar di galeri, jadi pindahkan ke komputer.
- **Pilih** menandai beberapa file untuk dipindahkan atau dihapus.
- **Kosongkan semua** menghapus semua foto dan video buatan aplikasi ini yang sedang terjangkau, termasuk di flashdisk yang tercolok.
- Penghapusan selalu dikonfirmasi, dan pilihan awalnya "Batal". File yang sudah dihapus tidak bisa dikembalikan.

![Galeri dengan beberapa file terpilih](docs/layar-galeri.png)

### Jendela kecil
Setelah **Jendela kecil** ditekan, jendela langsung bisa diatur:

| Remote | Fungsi |
|---|---|
| Panah | Menggeser. Tahan supaya lebih cepat |
| OK | Berganti antara geser dan ubah ukuran |
| Kembali | Selesai |
| Tahan OK | Menutup kamera |

Setelah selesai, atau 10 detik tanpa tombol, remote kembali mengendalikan aplikasi lain. Untuk mengaturnya lagi, buka Kamera KUKA lalu tekan Jendela kecil.

### HP dan laptop
1. Tekan **HP & Mac** di TV, lalu scan QR atau ketik alamat yang tampil.
2. Browser akan memperingatkan soal sertifikat, karena sertifikatnya dibuat oleh TV sendiri. Lanjutkan hanya bila alamatnya sama dengan yang tampil di TV.
3. Pilih **Jadikan kamera**, **Jadikan mic**, atau pakai tombolnya sebagai remote.
4. **Putuskan** di TV mematikan sambungan. **Ganti kode** memutus semua perangkat lama.

QR dan alamatnya memuat kode akses, jadi jangan dibagikan. Pakai hanya di WiFi yang dipercaya.

## Hasil pengujian

### Di TV
Diuji pada TV dan webcam di atas, Desember 2026. Tiap angka berasal dari versi yang disebut dan belum diulang di versi lain.

| Pengujian | Versi | Hasil |
|---|---|---|
| Pratinjau 2K, 15 menit | 1.5 | 30 FPS. CPU naik dari 71 °C lalu stabil di 87–88 °C, memakai sekitar 1,8 dari 4 inti dan RAM 95–115 MB |
| Kestabilan, sekitar 30 menit | 1.5 | Tidak ada gambar putus dan tidak ada crash |
| Rekam dalam mode 2K (file 1080p) | 1.5 | Rata-rata 27,7 FPS, detik terburuk 19 FPS. Agak tersendat |
| Pratinjau Full HD, sekitar 14 menit | 1.4 | 30 FPS atau lebih, sekitar 80 °C |
| Rekam Full HD, 60 detik | 1.4 | 32 FPS dengan suara |
| Peringatan panas | 1.5 | Muncul di 90 °C. Didiamkan tetap 2K, OK pindah ke 1080p dan suhu turun ke 85 °C |
| Kamera, mic, dan sambungan HP mati setelah tombol Home | 1.4, 1.5 | Lolos |
| Jendela kecil digeser dan diubah ukurannya, remote kembali ke aplikasi lain | 1.4 | Lolos |
| Galeri: lihat foto, putar dan geser video, pilih, hapus | 1.6 | Lolos |
| Mic mati saat dibuka, menyala hanya saat merekam atau dinyalakan manual | 1.6 | Lolos |
| Folder foto dan video terpisah, file lama tetap utuh | 1.6 | Lolos |

Di versi 1.4 gambar webcam sempat putus beberapa kali. Di versi 1.5 hal itu tidak terjadi lagi selama tes. Panas dan FPS tidak diukur ulang di 1.6.

### Tanpa TV
Source di repo ini berhasil dibangun dari awal. Tes berikut lolos: 6 tes layar dan galeri, mesin webcam dengan webcam tiruan (termasuk paket rusak dan memori habis), protokol UVC, pembuat QR, mode Auto, dan penulis AVI. Halaman HP pernah dicoba di Chrome komputer pada versi 1.1 dan 1.2.

### Belum diuji di TV
- Kamera dan mic dari HP lewat WiFi sungguhan, termasuk iPhone. Baru dipastikan alamatnya bisa dijangkau dari laptop.
- Rekaman AVI dan penyimpanan atau pemindahan ke flashdisk.
- Menyelesaikan "Kosongkan semua". Baru dicoba sampai layar konfirmasi, lalu dibatalkan.
- Kualitas Auto dan tombol "Tetap 2K".
- Pemakaian terus-menerus lebih dari 30 menit.
- TV dan webcam model lain.

### Kekurangan yang diketahui
- Ukuran file terpotong di thumbnail video.
- Sekali tekan panah hanya menggeser jendela kecil sedikit.

## Masalah umum

| Gejala | Coba |
|---|---|
| Webcam tidak terdeteksi | Cabut dan colok lagi, coba port USB lain, dan pastikan akses USB diizinkan |
| Gambar putus atau webcam lepas berulang | Coba port lain, kabel lebih pendek, atau hub USB dengan daya sendiri |
| FPS turun di ruangan gelap | Tambah cahaya. Banyak webcam melambat saat gelap |
| Rekaman tersendat atau TV panas | Pakai Kualitas Full HD atau Ringan |
| Suhu CPU tidak tampil | Berikan izin DUMP. Sebagian TV mungkin tidak melaporkan suhu |
| Jendela kecil belum diizinkan | Jalankan perintah `appops` di bagian Pasang |
| HP tidak bisa menyambung | Pastikan WiFi-nya sama, dan jaringan tamu atau isolasi perangkat tidak aktif |
| Video 2K tersimpan sebagai 1080p | Itu batas MP4 di TV yang diuji. AVI menyimpan gambar asli webcam |

## Privasi dan izin
- Kode aplikasi tidak menghubungi server luar. Foto dan video tersimpan di TV atau tempat yang dipilih.
- Kamera, mic, dan sambungan HP dirancang mati saat aplikasi ditutup, Home ditekan, atau TV siaga. Pengecualiannya jendela kecil, yang memang menjaga kamera tetap menyala.
- Sambungan HP mati sampai tombol HP & Mac ditekan. Setelah itu ia aktif lagi setiap aplikasi dibuka, sampai Putuskan dipilih. Isinya terenkripsi (HTTPS) dan butuh kode dari QR.

| Izin | Untuk |
|---|---|
| CAMERA, RECORD_AUDIO | Webcam dan mic |
| INTERNET | Menerima HP dan laptop di WiFi yang sama |
| ACCESS_WIFI_STATE | Kuat sinyal di Diagnostik. Nama WiFi tidak dibaca |
| SYSTEM_ALERT_WINDOW, FOREGROUND_SERVICE | Jendela kecil |
| WAKE_LOCK | Menjaga WiFi tetap responsif saat HP tersambung |
| DUMP | Suhu CPU, hanya aktif bila diberikan lewat adb |

## Build dari source
Butuh JDK 17 atau lebih baru, Gradle 8.14, Android SDK 34, NDK 27.2.12479018, CMake, dan Ninja.

    export ANDROID_HOME=/path/ke/sdk
    export ANDROID_NDK=$ANDROID_HOME/ndk/27.2.12479018
    ./scripts/build-libjpeg.sh
    gradle assembleRelease testReleaseUnitTest

Tanpa kunci, hasilnya `app-release-unsigned.apk` yang harus ditandatangani dulu dengan `apksigner`. Untuk menandatangani otomatis, isi `KAMERA_KEY_DIR` dengan folder berisi file kunci dan `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`). Untuk sekadar mencoba, `gradle assembleDebug` menghasilkan APK yang langsung bisa dipasang.

APK dengan kunci berbeda tidak bisa menimpa versi yang sudah terpasang. Jangan pernah memasukkan kunci ke repo.

| Folder | Isi |
|---|---|
| `app/src/main/cpp` | Protokol UVC, akses USB, dan pembuka gambar JPEG |
| `app/src/main/java` | Layar TV, perekam, galeri, jendela kecil, dan server HP |
| `app/src/main/assets/web` | Halaman untuk HP dan laptop |
| `app/src/test`, `tests` | Tes tanpa TV |

## Pustaka pihak ketiga
[libjpeg-turbo 3.1.0](https://github.com/libjpeg-turbo/libjpeg-turbo) ([lisensi](licenses/libjpeg-turbo.md)), diunduh dari rilis resminya dan diperiksa dengan SHA-256, serta runtime C++ dari Android NDK. *This software is based in part on the work of the Independent JPEG Group.* Robolectric dan JUnit hanya untuk tes dan tidak masuk APK.

## Lisensi
Kode Kamera KUKA memakai [lisensi MIT](LICENSE): bebas dipakai, diubah, dan disebarkan selama pemberitahuan hak cipta dan lisensinya tetap disertakan. Aplikasi disediakan apa adanya, tanpa jaminan. libjpeg-turbo tetap memakai [lisensinya sendiri](licenses/libjpeg-turbo.md).
