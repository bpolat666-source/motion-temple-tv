# Motion Temple TV (TCL 55C715 / Mali-470 Uyumlu)

TCL 55C715 (BeyondTV2 / Mali-470) ve Android TV cihazları için hazırlanmış, **Native Android Camera2** düşük gecikmeli hareket takipli (WebView yedekli) 3D perspektifli koşu oyunu.

## Klasör Yapısı

- `.github/workflows/build-apk.yml` — Sabit APK derleme akışı (bir daha düzenlenmesi gerekmez).
- `app/dev-debug.keystore` — Sabit geliştirme imzası; yeni sürümler TV'de eski sürümü silmeden doğrudan üzerine kurulur.
- `app/src/main/java/com/motiontemple/tv/`
  - `MainActivity.java` — Android TV tam ekran, kumanda D-Pad girişi ve WebView/Native Kamera köprüsü.
  - `NativeCameraTracker.java` — Android Camera2 Y-kanalı (gri ton) üzerinden doğrudan 30 FPS hareket takibi.
  - `CameraOverlayView.java` — Canlı şerit çizgileri, yeşil hareket haritası ve sarı takip noktası.
- `app/src/main/assets/`
  - `index.html` — HUD ve menü iskeleti (bilgisayarda doğrudan tarayıcıyla da test edilebilir).
  - `css/style.css` — Android TV ekranı stilleri.
  - `js/main.js` — Ana döngü, kumanda/klavye ve menü yönetimi.
  - `js/camera.js` — Native kamera köprüsü + WebView `getUserMedia` otomatik yedek motoru.
  - `js/world.js` — 3 şeritli koşu fiziği, engeller, altınlar ve skor sistemi.
  - `js/renderer.js` — Mali-470 uyumlu 60 FPS 3D perspektif tapınak motoru.
  - `js/audio.js` — Web Audio ses efektleri.

## Kurulum (GitHub'a Yükleme)

1. Depodaki eski `motion-temple-tv-godot.zip` dosyasını silin.
2. Bu ZIP içindeki tüm dosya ve klasörleri (`.github`, `app`, `build.gradle`, `settings.gradle`, `gradle.properties`) deponuzun **ana dizinine** çıkarıp yükleyin.
3. GitHub **Actions** sekmesinde `Build Motion Temple TV APK` otomatik çalışır ve `MotionTempleTV-TCL55C715-APK` dosyasını üretir.
4. **Not:** Eski imzalı APK'yı **son bir kez** TV'den kaldırıp bu projeden çıkan ilk APK'yı kurun. Bundan sonraki tüm güncellemeler doğrudan üzerine kurulacaktır.
