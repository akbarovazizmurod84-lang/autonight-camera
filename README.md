# Auto Night Kamera — Android ilova (Galaxy S22 Ultra)

Texnik topshiriq asosida yozilgan kamera ilovasi: qorong'uda ekspozitsiya, fokus va
fonarni o'zi boshqaradi. Til: Kotlin, interfeys: Jetpack Compose, kamera: CameraX va Camera2 interop.

---

## APK qanday olinadi (dasturlashsiz, eng oson yo'l — GitHub)

Kompyuterga hech narsa o'rnatish shart emas. GitHub APK'ni o'zi yig'ib beradi.

1. **github.com** saytida ro'yxatdan o'ting (bepul).
2. O'ng yuqoridagi **+** → **New repository** ni bosing. Nom bering, masalan
   `AutoNightCamera`. **Private** tanlang. **Create repository** ni bosing.
3. Ochilgan sahifada **uploading an existing file** havolasini bosing.
4. Kompyuterda `AutoNightCamera.zip` faylini oching (sichqonchaning o'ng tugmasi →
   **Извлечь все…**). Ochilgan papka **ichidagi hamma narsani** brauzer oynasiga sudrab tashlang.
   ⚠️ `.github` papkasi ham yuklanganini tekshiring — APK aynan shu papkadagi sozlama orqali yig'iladi.
   Ko'rinmasa, Provodnikda **Вид** → **Показать** → **Скрытые элементы** ni yoqing.
5. Pastdagi **Commit changes** tugmasini bosing.
6. Yuqoridagi **Actions** bo'limiga o'ting. "APK yig'ish" jarayoni o'zi boshlanadi
   (boshlanmasa: **APK yig'ish** → **Run workflow**). 5–8 daqiqa kuting, yashil ✓ belgisi chiqadi.
7. Jarayon ustiga bosing → pastda **Artifacts** → **AutoNightCamera-apk** ni yuklab oling.
   Ichida `app-debug.apk` bo'ladi.

Agar qizil ✗ chiqsa: jarayonni ochib, xato matnini nusxalab menga yuboring — tuzatib beraman.

## Telefonga o'rnatish

1. `app-debug.apk` faylini telefonga o'tkazing (USB kabel, Telegram "Saqlangan xabarlar" va h.k.).
2. Faylni oching. Telefon "noma'lum manbalar"dan o'rnatishga ruxsat so'raydi —
   **Sozlamalar / Настройки** → **Разрешить из этого источника** ni yoqing.
3. **O'rnatish / Установить** ni bosing.
4. Birinchi ochishda kamera va mikrofon ruxsatini bering.

## Muqobil yo'l: Android Studio

1. **Android Studio** ni o'rnating (developer.android.com/studio).
2. **File → Open** → `AutoNightCamera` papkasini tanlang. Gradle yuklanishini kuting.
3. **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
4. Tayyor fayl: `app/build/outputs/apk/debug/app-debug.apk`.

---

## TZ bo'yicha nima qilingan

| TZ bandi | Holati |
|---|---|
| 2.1 Tez ishga tushish, to'liq ekran preview, old/orqa kamera | ✅ |
| 2.2 Yorqinlik + gistogramma, ISO → shutter → AE kompensatsiya, shutter chegarasi (rasm 1/15 s, video 1/FPS), silliq qaytish | ✅ `LowLightController.kt` |
| 2.3 Doimiy AF, Laplacian keskinligi bo'yicha qayta fokus, qorong'uda fonar bilan fokus, bosib fokuslash | ✅ |
| 2.4 Avto fonar, 3 s gisterezis, o'chirib qo'yish mumkin | ✅ |
| 2.5 NR HIGH_QUALITY, rasmga CLAHE, Night rejimi (CameraX Extensions) | ✅ (TFLite modeli yo'q — pastga qarang) |
| 2.6 Rasm, FHD/4K 60 FPS video, galereyaga saqlash, miniatura | ✅ (kodek — pastga qarang) |
| 2.7 Minimal qorong'u interfeys, "Auto Night" va fonar indikatori, o'zbek tili | ✅ |
| 2.8 OIS doim yoqiq, yengil EIS, qo'llab-quvvatlanmasa xabar, o'chirish mumkin | ✅ |
| 2.9 0.6/1/3/10x tugmalar, ushlab turilsa yoysimon g'ildirak, chimchilash, log shkala, ease-in-out 0,4 s, zoomda AE/AWB qotiriladi, 30x gacha | ✅ |
| 2.10 Qo'lda vspishka, qizib ketsa o'chadi va xabar | ✅ |

## TZ'dan farqlar (ochiq aytib o'tilgan)

- **Kodek H.264, HEVC emas.** CameraX videoni H.264 da yozadi, HEVC ni tanlash imkoni hozircha ochiq emas.
  HEVC uchun yozish qismini MediaCodec orqali qo'lda qilish kerak (taxminan +1 hafta ish).
- **TensorFlow Lite (Zero-DCE) modeli qo'shilmagan.** Rasmni yoritish uchun CLAHE algoritmi
  Kotlin'da o'zimiz yozildi (OpenCV'siz, APK kichik qoladi). Model faylini keyin qo'shish mumkin.
- **EIS kadr qirqilishi ≤5%** ni Android API orqali aniq belgilab bo'lmaydi: Samsung'ning
  standart EIS darajasi ishlatiladi.
- **Samsung Night rejimi** faqat rasm rejimida va telefon CameraX Extensions'ni qo'llab-quvvatlasa ishlaydi.
  Bu rejimda qo'lda ISO boshqaruvi o'chadi (Samsung o'zi boshqaradi). Sozlamalardan o'chirish mumkin.
- Kod bu yerda real telefonda **sinab ko'rilmagan**. TZ 9-bo'limidagi qabul mezonlarini S22 Ultra'da
  tekshirish kerak (qorong'u xonada 1–5 lyuks va h.k.).

## Fayllar tuzilishi

```
app/src/main/java/uz/autonight/camera/
├── MainActivity.kt          — ruxsatlar va ishga tushirish
├── CameraViewModel.kt       — MVVM: holat, suratga olish, video, zoom, harorat nazorati
├── camera/
│   ├── CameraEngine.kt      — CameraX + Camera2 interop (ISO, shutter, FPS, OIS/EIS, NR)
│   ├── LowLightController.kt— qorong'uda avtomatik boshqaruv algoritmi
│   ├── FrameAnalyzer.kt     — har kadr: yorqinlik, gistogramma, keskinlik
│   ├── ImageEnhancer.kt     — CLAHE bilan yoritish
│   └── MediaSaver.kt        — galereyaga saqlash (DCIM/AutoNight)
└── ui/CameraScreen.kt       — Compose interfeys
.github/workflows/build-apk.yml — GitHub'da avtomatik APK yig'ish
```

Til qo'shish: `app/src/main/res/values-ru/strings.xml` va `values-en/strings.xml` yarating,
`values/strings.xml` dagi qatorlarni tarjima qiling.
