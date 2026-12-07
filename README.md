# SwiftTranslate

Tamamen **cihaz üzerinde** çalışan, sunucusuz bir çeviri yardımcısı: yüzen 🔍 büyüteci bir
mesajın veya metin kutusunun üzerine bırakın; metin cihazın kendi çeviri motoruyla
(Google ML Kit) çevrilip kutunun içine yazılsın ya da sesli okuma ve kopyalama düğmeli bir
kart olarak açılsın. Metin hiçbir sunucuya gönderilmez.

```
android-client/                     Android uygulaması (Kotlin)
  app/src/main/java/com/swifttranslate/
    core/privacy/PrivacyRedactor.kt        RAM'de {{TAG_N}} maskeleme + restore + wipe
    core/translate/TranslateEngine.kt       ML Kit cihaz içi çeviri + dil algılama + model indirme
    core/settings/LanguageOptions.kt        hazır dil çiftleri (Fince/Türkçe/İngilizce)
    core/context/ConversationContext.kt     (kullanılmıyor) sunucu döneminden kalan bağlam modülü
    service/SwiftTranslateAccessibilityService.kt  büyüteç koordinatı + odaklı alan okuma/yazma
    service/FloatingBubbleService.kt        sürüklenebilir 🔍 baloncuk + radyal menü + sonuç kartı
    MainActivity.kt                         izin rozetleri, dil paketleri, baloncuk anahtarı
  app/src/main/res/xml/accessibility_service_config.xml
  app/src/main/AndroidManifest.xml
  app/src/test/java/com/swifttranslate/
    core/privacy/PrivacyRedactorTest.kt     24 test
    core/context/ConversationContextTest.kt  8 test
    core/settings/LanguageOptionsTest.kt     2 test
cloud-orchestrator/                 (uygulama tarafından kullanılmıyor) eski edge Worker
.github/workflows/build.yml         CI: cloud testleri + Android birim testi + debug APK
```

## 1. Nasıl çalışır

1. Ana ekranda **erişilebilirlik** ve **ekran üstünde gösterme** izinlerini verin.
2. **Dil paketlerini** (Türkçe, Fince, İngilizce) tek dokunuşla indirin. Paket bir kez
   indirilir; sonrasında çeviri internet olmadan çalışır.
3. **Baloncuğu Başlat**'a dokunun. Ekranda 56dp'lik 🔍 baloncuğu görünür ve sürüklenebilir.
4. **Sürükle-bırak (büyüteç)**: baloncuğu bir mesajın üzerine bırakın — çeviri kartı açılır
   (🔊 sesli okuma, ⧉ kopyala). Bir yazı kutusunun üzerine bırakın — çeviri doğrudan
   kutunun içine `ACTION_SET_TEXT` ile yazılır.
5. **Tek dokunuş**: merkezde ✕, ortada `[ Türkçe ⇄ Fince ]` dil kapsülü (dokununca yön
   değişir) ve çevresinde 🌐 çevir, 🔊 dinle, ⧉ kopyala, ↺ geri al düğmeleri açılır.

Okuma her zaman kullanıcı eylemiyle başlar; arka planda metin toplanmaz.

## 2. Gizlilik modeli

1. Okunan metin `PrivacyRedactor` ile RAM'de taranır: API anahtarı, IBAN (mod-97), kredi
   kartı (Luhn), URL, e-posta, `@mention` ve 4-8 haneli OTP. Her değer kasaya `CharArray`
   olarak yazılır, metinde `{{TAG_N}}` yer tutucusu bırakılır.
2. Maskelenmiş metin ML Kit'e verilir. Kaynak dil `auto` ise `language-id` ile algılanır;
   hedef dil paketi yoksa `downloadModelIfNeeded` ile indirilir.
3. Dönen çeviride yer tutucuların hepsi duruyorsa `restoreAndWipe()` sırları geri koyar ve
   kasayı sıfırlar. Bir yer tutucu kaybolduysa metin **değiştirilmez**.
4. Sonuç kutuya yazılır veya kartta gösterilir; orijinal metin 2 dakika boyunca "geri al"
   için tutulur, sonra silinir.

Kurallar:

- `isPassword` veya şifre/PIN/OTP izi taşıyan alanlar **hiç okunmaz**, yazılmaz
  (kendisi + 8 atası kontrol edilir).
- Metin cihazdan çıkmaz: ağ yalnızca dil paketi indirmek için kullanılır; metin, çeviri
  veya sır hiçbir isteğe eklenmez, diske yazılmaz, log'lanmaz.
- Jest, ekran görüntüsü ve OCR izinleri istenmez; görüntü hiçbir zaman yakalanmaz.
- Metin içinde hazır bulunan `{{...}}` dizeleri `{{LITERAL_N}}` olarak maskelenir; model
  kaynaklı yer tutucu enjeksiyonu kasadaki bir sırrı başka yere taşıyamaz.

## 3. Android uygulaması

### Gereksinimler

- JDK 17, Android SDK 34, Gradle 8.7+ (Android Studio ile açmak en hızlı yol).
- `minSdk 26`, `targetSdk 34`.

### Derleme

Android Studio ile `android-client` klasörünü açıp **Run** yeterlidir. Komut satırından:

```bash
cd android-client
./gradlew testDebugUnitTest assembleDebug
```

APK: `android-client/app/build/outputs/apk/debug/app-debug.apk`.

### Bağımlılıklar

| Paket | Sürüm | Görev |
| --- | --- | --- |
| `com.google.mlkit:translate` | 17.0.3 | cihaz içi çeviri + dil paketi yönetimi |
| `com.google.mlkit:language-id` | 17.0.5 | `auto` kaynak dil algılama |
| `androidx.core:core-ktx` | 1.13.1 | uyumluluk yardımcıları |

### Test adımları

1. `cd android-client && ./gradlew testDebugUnitTest` — 34 test çalışır:
   `PrivacyRedactorTest` (24), `ConversationContextTest` (8), `LanguageOptionsTest` (2).
2. Cihazda: iki izni verin, üç dil paketini indirin, baloncuğu başlatın.
3. WhatsApp/Telegram'da bir mesajın üzerine 🔍 bırakın: çeviri kartı açılmalı, 🔊 metni
   okumalı, ⧉ panoya kopyalamalı.
4. Bir yazı kutusunun üzerine bırakın: çeviri kutunun içine yazılmalı.
5. Bir şifre alanının üzerine bırakın: "Güvenli alanlar çevrilmez" uyarısı çıkmalı,
   hiçbir okuma/yazma yapılmamalı.
6. Baloncuğa dokunun: radyal menü açılmalı; kapsüle dokununca dil yönü değişmeli.
7. Uçak moduna geçin (paketler indirildikten sonra): çeviri çalışmaya devam etmeli.

## 4. CI (GitHub Actions)

`.github/workflows/build.yml` iki iş çalıştırır:

- **cloud-orchestrator**: Node 20 + `npm ci` → `npm run typecheck` → `npm test`
  (depodaki eski Worker'ın kendi testleri; Android uygulaması bu servisi kullanmaz).
- **android**: JDK 17 (Temurin) + Android SDK 34 + Gradle 8.7 → `./gradlew testDebugUnitTest`
  → `./gradlew assembleDebug` → `swifttranslate-debug-apk` artifact'ı (14 gün) ve birim test
  raporu yüklenir.

Gradle 8.7 wrapper depoda tutulur; CI yine de `gradle wrapper --gradle-version 8.7` ile
aynı sürümü üretir. Debug APK adımı başarısız olursa artifact yüklenmez
(`if-no-files-found: error`).

## 5. Google Play notları

- Erişilebilirlik servisi tüm uygulamalarda çalışabilir (büyüteç her yerde okumalı), ancak
  yalnızca kullanıcı eylemiyle okuma yapar; arka planda olay işlemez.
- İlk açılışta **öne çıkan açık rıza** (prominent disclosure) ekranı zorunludur; kullanıcı
  reddederse uygulama kapanır ve hiçbir izin istenmez.
- `SYSTEM_ALERT_WINDOW` yalnızca kullanıcının başlattığı baloncuk için,
  `FOREGROUND_SERVICE_SPECIAL_USE` ise baloncuğun arka planda öldürülmemesi için istenir.
  Play Konsolu'nda erişilebilirlik beyanına ek olarak "special use" foreground service
  beyanı da doldurulmalıdır.
- Bildirim izni (`POST_NOTIFICATIONS`, Android 13+) reddedilirse baloncuk çalışmaya devam
  eder; yalnızca kalıcı bildirim görünmez.
- `isAccessibilityTool` **false** bırakılmıştır (uygulama bir erişilebilirlik aracı değil,
  çeviri yardımcısıdır). Play Konsolu'nda AccessibilityService API beyanı doldurulmalı,
  gizlilik politikası ve veri güvenliği formu yayınlanmalıdır.
- `allowBackup=false`: tercihler ve kasa yedeğe çıkmaz.
- ML Kit dil paketleri uygulama boyutunu artırır; Play'de App Bundle kullanıldığında
  paketler cihaz bazında indirilir.

## 6. Bilinen sınırlar

- ML Kit'in desteklediği dil çiftleriyle sınırlıdır; listede olmayan bir dil için "Desteklenmeyen
  hedef dil" uyarısı verilir.
- Dil paketi indirme internet ve Google Play hizmetlerini gerektirir; Play hizmetleri
  olmayan cihazlarda paket indirilemez, dolayısıyla çeviri yapılamaz.
- Erişilebilirlik API'si üçüncü taraf uygulamaların iç yapısına bağlıdır; bazı özel
  bileşenlerde (Canvas/WebView tabanlı sohbetler) metin düğümü bulunamayabilir.
- Büyüteç ekran koordinatındaki en küçük metin düğümünü seçer; aynı noktada iç içe
  düğümler varsa en derin olan kazanır.
- Sesli okuma cihazın TTS motoruna bağlıdır; motor veya dil sesi yoksa "Sesli okuma
  kullanılamıyor" uyarısı verilir.
- Kasa tek oturumludur: aynı anda tek çeviri uçuştadır.
- JVM'de ara `String` kopyaları GC'ye bırakılır; `CharArray` sıfırlama garantisi uygulama
  belleği içindir, işletim sistemi swap'ını kapsamaz.
