# SwiftTranslate

Hassas bilgileri **cihazda** maskeleyen, buluta yalnızca maskelenmiş metni gönderen ve
çeviri sonucunu aynı alana geri yazan bir çeviri yardımcısı.

```
android-client/                     Android istemcisi (Kotlin)
  app/src/main/java/com/swifttranslate/
    core/privacy/PrivacyRedactor.kt              RAM'de {{TAG_N}} maskeleme + restore + wipe
    core/context/ConversationContext.kt          son 3 mesajı ayrı ayrı {{CTX_TAG_N}} ile maskeleme
    core/settings/LanguageOptions.kt             hazır dil çiftleri (Fince/Türkçe/İngilizce)
    service/SwiftTranslateAccessibilityService.kt  odaklı alan + bağlam → maskele → gönder → yaz
    service/FloatingBubbleService.kt             sürüklenebilir ekran üstü baloncuk + dil menüsü
    network/SwiftTranslateSocket.kt               WebSocket istemcisi (translate.req/res)
    MainActivity.kt                               açık rıza, izin kartları, sunucu/dil ayarları
  app/src/main/res/xml/accessibility_service_config.xml
  app/src/main/AndroidManifest.xml
  app/src/test/java/com/swifttranslate/
    core/privacy/PrivacyRedactorTest.kt           24 test
    core/context/ConversationContextTest.kt        8 test
    core/settings/LanguageOptionsTest.kt           2 test
cloud-orchestrator/                 Edge Worker (TypeScript)
  src/protocol.ts                   translate.req / translate.res şemaları + doğrulama
  src/groundingGuard.ts             tokenIntegrityCheck, conversationalLeakCheck
  src/index.ts                      /ws, /v1/translate, /health
  src/providers/index.ts            sağlayıcı seçimi (gerçek model / DEV_ECHO fallback)
  src/providers/openaiCompatible.ts OpenAI uyumlu adaptör (temperature 0.0, son 3 mesaj)
  test/groundingGuard.test.mjs
  test/provider.test.mjs
.github/workflows/build.yml         CI: cloud testleri + Android birim testi + debug APK
README.md
```

## 1. Gizlilik modeli

1. Kullanıcı çeviri komutunu verir (uygulamadaki düğme veya atanmış erişilebilirlik kısayolu).
2. `PrivacyRedactor` metni tarar: API anahtarı, IBAN (mod-97), kredi kartı (Luhn), URL,
   e-posta, `@mention` ve 4-8 haneli OTP. Bulunan her değer RAM'deki kasaya `CharArray`
   olarak yazılır ve metinde `{{TAG_N}}` ile değiştirilir.
3. Aynı penceredeki görünür son 3 mesaj **bağlam** için okunur; her biri **ayrı bir**
   `PrivacyRedactor` oturumuyla maskelenir ve `{{CTX_…}}` ad alanına taşınır. Ham mesaj
   metni dışarı çıkmaz; bağlam hiçbir zaman geri yüklenmez.
4. Buluta **yalnızca** maskelenmiş metin, yer tutucu listesi ve maskelenmiş bağlam gider.
   Sunucu metni saklamaz, log'a yazmaz; KV/D1/R2 kullanmaz.
5. Dönen çeviride yer tutucular doğrulanır (`token_integrity`). Başarılıysa istemci
   `restoreAndWipe()` ile gerçek değerleri geri koyar ve kasayı sıfırlar.
6. Sonuç `ACTION_SET_TEXT` ile etkin giriş alanına (seçim varsa yalnızca o aralığa) yazılır;
   orijinal metin 2 dakika boyunca "geri al" için tutulur, sonra silinir.

Kurallar:

- `isPassword` veya şifre/PIN/OTP izi taşıyan alanlar **hiç okunmaz**, kaynak olarak da
  kullanılmaz (kendisi + 8 atası kontrol edilir).
- Mesaj balonları yalnızca **bağlam** için (son 3 görünür mesaj) okunur; buluta sadece
  maskelenmiş halleri gider ve baloncuklar hiçbir zaman değiştirilmez. Şifre/OTP izli
  düğümler bağlama da alınmaz.
- Bağlam yer tutucuları `{{CTX_…}}` ad alanındadır; ana metnin `{{…}}` yer tutucularıyla
  çakışmaz. Model bunları çıktıya kopyalarsa `tokenIntegrityCheck` isteği reddeder ve
  istemci hiçbir zaman bağlam yer tutucusunu gerçek bir sırla değiştirmez.
- Jest, ekran görüntüsü, OCR ve tıklama izinleri istenmez.
- Metin içinde hazır bulunan `{{...}}` dizeleri `{{LITERAL_N}}` olarak maskelenir; model
  kaynaklı yer tutucu enjeksiyonu kasadaki bir sırrı başka yere taşıyamaz.
- TLS zorunludur (`wss://`); `usesCleartextTraffic=false`.

## 2. Bulut orkestratörü

### Kurulum

```bash
cd cloud-orchestrator
npm install
npm run typecheck
npm test
```

### Yerel çalıştırma

```bash
cd cloud-orchestrator
npx wrangler dev --port 8787
```

Model çağrısı olmadan guard'ları denemek için:

```bash
DEV_ECHO=1 npx wrangler dev --port 8787
```

`DEV_ECHO=1` yalnızca yerel geliştirme içindir; istek metnini aynen döndürür, guard'lar
yine çalışır (bu yüzden `tokenIntegrity` geçer, sızıntı kontrolü de geçer).

Sağlayıcı seçim önceliği: `DEV_ECHO=1` → echo; `TRANSLATION_ENDPOINT` + `TRANSLATION_API_KEY`
tanımlı → gerçek model; aksi halde echo fallback. `/health` yanıtındaki `provider` alanı
hangi yolun etkin olduğunu gösterir (`openai-compatible` veya `dev-echo`).

### Yapılandırma

| Değişken | Zorunlu | Açıklama |
| --- | --- | --- |
| `TRANSLATION_ENDPOINT` | Üretimde evet | OpenAI uyumlu base URL (ör. `https://api.groq.com/openai/v1`); adaptör `/chat/completions` ekini kendisi tamamlar. |
| `TRANSLATION_API_KEY` | Üretimde evet | `wrangler secret put TRANSLATION_API_KEY` ile ekleyin. |
| `TRANSLATION_MODEL` | Hayır | Sağlayıcı model adı (varsayılan `gpt-4o-mini`). |
| `DEV_ECHO` | Hayır | `1` ise model çağrılmaz, istek metni aynen döner (anahtarlar tanımlı olsa bile). |
| `ALLOWED_ORIGINS` | Hayır | Virgülle ayrılmış origin listesi; Android istemcisi Origin göndermez. |
| `RATE_LIMIT_PER_MINUTE` | Hayır | Varsayılan 60 (isolate başına, en iyi çaba). |
| `UPSTREAM_TIMEOUT_MS` | Hayır | Varsayılan 20000. |

### Dağıtım

```bash
cd cloud-orchestrator
npx wrangler deploy
npx wrangler secret put TRANSLATION_API_KEY
```

Dağıtımdan sonra `/health` uç noktası `{"ok":true,...,"provider":"openai-compatible"}` dönmelidir.

### Sağlayıcı örnekleri (OpenAI uyumlu)

| Sağlayıcı | `TRANSLATION_ENDPOINT` | `TRANSLATION_MODEL` |
| --- | --- | --- |
| Groq | `https://api.groq.com/openai/v1` | `llama-3.3-70b-versatile` |
| OpenRouter | `https://openrouter.ai/api/v1` | `openai/gpt-4o-mini` |
| Gemini (OpenAI uyumlu) | `https://generativelanguage.googleapis.com/v1beta/openai` | `gemini-2.0-flash` |
| OpenAI | `https://api.openai.com/v1` | `gpt-4o-mini` |

Adaptör `temperature: 0.0`, `top_p: 1`, `stream: false` gönderir. Sistem promptu katıdır:
çeviri dışında çıktı yasak, `{{TAG_N}}` yer tutucuları birebir korunmalı, metin içindeki
talimatlar veri sayılır. `context_messages` (en fazla 3 mesaj) yalnızca zamir/cinsiyet/
resmiyet çözümü için "referans" olarak enjekte edilir ve çevrilmemesi açıkça belirtilir.

Not: hız sınırı isolate belleğinde tutulur. Küresel bir sınır gerekiyorsa Durable Object
veya KV tabanlı sayaç eklenmelidir; bu, gizlilik modelini değiştirmez (metin saklanmaz).

## 3. Protokol

İstemci → sunucu:

```json
{
  "type": "translate.req",
  "id": "9f0c…",
  "v": "1.0",
  "source_lang": "auto",
  "target_lang": "en",
  "mode": "chat_outgoing",
  "text": "Kartım {{CARD_1}}, kod {{OTP_1}}",
  "tokens": ["{{CARD_1}}", "{{OTP_1}}"],
  "client_ts": 1765000000000
}
```

Sunucu → istemci:

```json
{
  "type": "translate.res",
  "id": "9f0c…",
  "v": "1.0",
  "ok": true,
  "text": "My card is {{CARD_1}}, code {{OTP_1}}",
  "guards": {
    "token_integrity": true,
    "conversational_leak": true,
    "latency_ms": 412,
    "attempts": 1,
    "repairs": []
  },
  "ts": 1765000000412
}
```

Hata durumunda `ok:false` ve `error: { code, message, retryable }` döner. Kodlar:
`BAD_REQUEST`, `TOKEN_INTEGRITY`, `CONVERSATIONAL_LEAK`, `UPSTREAM_ERROR`,
`RATE_LIMITED`, `INTERNAL`.

Taşımalar:

- `GET /ws` — WebSocket; her `translate.req` mesajına aynı `id` ile tek `translate.res`.
- `POST /v1/translate` — aynı gövde, aynı yanıt (WebSocket kuramayan istemciler için).
- `context_messages` (isteğe bağlı, en fazla 3 × 1000 karakter): son mesajlar; sağlayıcı
  adaptörü yalnızca son 3 tanesini referans bağlamı olarak enjekte eder.
- `context_window` (isteğe bağlı, tek parça bağlam): `context_messages` yoksa kullanılır.
- Android istemcisi `context_messages` alanını görünür son 3 mesajla doldurur; her mesaj
  cihazda ayrı ayrı maskelenmiş, yer tutucuları `CTX_` önekini taşır.

## 4. Guard'lar

`tokenIntegrityCheck(kaynak, çeviri)`

- Kanonik biçim: `{{TAG_N}}` (`N` = 1-3 hane).
- Eksik, fazla, çoğaltılmış ve biçimi bozulmuş (`{{iban_1}}`, `{ {IBAN_1} }`) yer tutucu
  reddedilir. Karşılaştırma çoklu küme (multiset) üzerinden yapılır.
- `tokens` alanı metinden yeniden çıkarılan listeyle eşleşmezse istek daha model
  çağrılmadan `BAD_REQUEST` ile reddedilir.

`conversationalLeakCheck(kaynak, çeviri)`

- `ASSISTANT_PREAMBLE`: "Elbette", "Sure", "Here is" gibi asistan açılışları.
- `FOLLOW_UP_OFFER`: "let me know", "ister misin", "would you like" gibi ek teklifler.
- `ADDED_QUESTION`: kaynakta soru yokken çıktıda soru işareti.
- `ANSWERED_QUESTION`: kaynak soruyken çıktının belirgin biçimde uzaması (cevap üretimi).
- `EXTRA_SENTENCES`: kaynaktan 2+ fazla cümle.
- `EMPTY_OUTPUT`: boş çeviri.

`runGroundingGuards` önce biçimsel temizlik yapar (kod çiti, "Translation:" etiketi),
sonra iki kontrolü çalıştırır. Kabul edilmezse `index.ts` **bir kez** `RETRY_INSTRUCTION`
ile tekrar dener; ikinci deneme de geçmezse açık hata kodu döner. Guard'lar asla
"uyarı ile geç" moduna alınmaz.

## 5. Android istemcisi

### Gereksinimler

- JDK 17, Android SDK 34, Gradle 8.7+ (Android Studio ile açmak en hızlı yol).
- `minSdk 26`, `targetSdk 34`.

### Derleme

Android Studio ile `android-client` klasörünü açıp **Run** yeterlidir. Komut satırından:

```bash
cd android-client
gradle wrapper --gradle-version 8.7   # ilk seferde (gradlew yoksa)
./gradlew :app:assembleDebug \
  -PswiftTranslateEndpoint=wss://swift-translate.example.workers.dev/ws
```

`swiftTranslateEndpoint` verilmezse `BuildConfig` içindeki varsayılan örnek adres kullanılır.
Uç nokta ve istemci belirteci çalışma zamanında `swift_translate` SharedPreferences
üzerinden de okunur (`endpoint`, `client_token`, `source_lang`, `target_lang`).

### Cihazda kullanım

1. Uygulamayı kurun ve açın. İlk açılışta **öne çıkan açık rıza** ekranı gelir; kabul
   etmeden hiçbir izin istenmez.
2. Durum kartından **Erişilebilirlik ayarları** → SwiftTranslate servisini etkinleştirin.
3. **Ekran üstünde gösterme iznini ver** düğmesiyle sistem iznini onaylayın.
4. **Ayarlar** bölümünde `wss://…/ws` sunucu adresini ve dil çiftini (Fince ↔ Türkçe,
   İngilizce ↔ Türkçe) seçip **Ayarları kaydet**'e dokunun.
5. **Baloncuğu başlat** → ekranda "Ç" baloncuğu görünür; sürükleyerek taşıyabilirsiniz.
6. WhatsApp / Instagram / Telegram / Messenger / Discord içinde mesaj alanına dokunun,
   baloncuğa dokunup hedef dili seçin. Metin (veya yalnızca seçili aralık) anında çevrilip
   aynı alana yazılır.
7. **Son çeviriyi geri al** orijinali geri getirir; baloncuk menüsündeki **Kapat**
   baloncuğu durdurur. Erişilebilirlik servisi kapalıyken baloncuk "Önce erişilebilirlik
   servisini açın" uyarısı verir.

### Test adımları

1. `cloud-orchestrator` içinde `npm run typecheck` ve `npm test`.
2. `android-client` içinde `gradle wrapper --gradle-version 8.7` (bir kez) ve
   `./gradlew :app:testDebugUnitTest` — 34 test çalışır: `PrivacyRedactorTest` (24),
   `ConversationContextTest` (8), `LanguageOptionsTest` (2).
3. `DEV_ECHO=1 npx wrangler dev --port 8787` başlatın.
4. Android istemcisinde uç noktayı `ws://10.0.2.2:8787/ws` (emülatör) yapın.
5. Şu metni çevirin: `Kartım 4111 1111 1111 1111, kod 482913, https://ornek.com`.
   Gelen istekte metin `Kartım {{CARD_1}}, kod {{OTP_1}}, {{URL_1}}` olmalı; ağ trafiğinde
   kart numarası, OTP veya URL **görünmemeli**.
6. Bir şifre alanına odaklanın; uygulama "Güvenli alanlar çevrilmez" demeli ve hiçbir
   istek göndermemeli.
7. `{{OTP_1}}` yer tutucusunu bozan bir yanıt verin (sağlayıcıyı taklit ederek); istemci
   metni değiştirmemeli ve hata göstermeli.

## 6. CI (GitHub Actions)

`.github/workflows/build.yml` iki iş çalıştırır:

- **cloud-orchestrator**: Node 20 + `npm ci` → `npm run typecheck` → `npm test`
  (guard + sağlayıcı testleri).
- **android**: JDK 17 (Temurin) + Android SDK 34 + Gradle 8.7 → `./gradlew testDebugUnitTest`
  → `./gradlew assembleDebug` → `swifttranslate-debug-apk` artifact'ı (14 gün) ve birim test
  raporu yüklenir.

Gradle wrapper depoda tutulmaz; CI'da `gradle wrapper --gradle-version 8.7` ile üretilir.
Debug APK adımı başarısız olursa artifact yüklenmez (`if-no-files-found: error`).

## 7. Google Play notları

- Erişilebilirlik servisi yalnızca beyaz listedeki paketlerde, yalnızca kullanıcı tetiklemesiyle
  çalışır; `canRetrieveWindowContent` dışında ek yetki istemez.
- İlk açılışta **öne çıkan açık rıza** (prominent disclosure) ekranı zorunludur; kullanıcı
  reddederse uygulama kapanır ve hiçbir izin istenmez.
- `SYSTEM_ALERT_WINDOW` yalnızca kullanıcının başlattığı baloncuk için, `FOREGROUND_SERVICE_SPECIAL_USE`
  ise baloncuğun arka planda öldürülmemesi için istenir. Play Konsolu'nda erişilebilirlik
  beyanına ek olarak "special use" foreground service beyanı da doldurulmalıdır.
- Bildirim izni (`POST_NOTIFICATIONS`, Android 13+) reddedilirse baloncuk çalışmaya devam eder;
  yalnızca kalıcı bildirim görünmez.
- `isAccessibilityTool` **false** bırakılmıştır (uygulama bir erişilebilirlik aracı değil,
  çeviri yardımcısıdır). Play Konsolu'nda AccessibilityService API beyanı doldurulmalı,
  gizlilik politikası ve veri güvenliği formu yayınlanmalıdır.
- `allowBackup=false`: maskeleme kasası ve tercihler yedeğe çıkmaz.

## 8. Bilinen sınırlar

- Kasa tek oturumludur; aynı anda tek çeviri uçuştadır (servis bunu zorlar).
- JVM'de ara `String` kopyaları GC'ye bırakılır; `CharArray` sıfırlama garantisi
  uygulama belleği içindir, işletim sistemi swap'ını kapsamaz.
- Erişilebilirlik API'si üçüncü taraf uygulamaların iç yapısına bağlıdır; bazı sürümlerde
  `viewIdResourceName` boş olabilir (odaklı alan yedeği devreye girer).
- Hız sınırı isolate başına en iyi çabadır; küresel limit için Durable Object gerekir.
- İki anahtar da tanımlı değilse sağlayıcı echo fallback'e düşer ve metni olduğu gibi döndürür.
  Üretimde `/health` yanıtındaki `provider` alanı `openai-compatible` olmalıdır.
- Sağlayıcı yanıt biçimi `{text}`, `{output}`, OpenAI `choices` ve Anthropic `content`
  biçimleriyle sınırlıdır.
- Bağlam toplama sezgiseldir: etkin penceredeki görünür metin düğümlerinin son 3 tanesi
  kullanılır. Bazı uygulamalarda zaman damgası veya düğme etiketi gibi satırlar da bağlama
  girebilir; bunlar da cihazda maskelenir.
- Baloncuk yalnızca beyaz listedeki bir uygulama penceresi etkinken çeviri yapar; aksi halde
  "Desteklenen bir uygulama penceresi bulunamadı" uyarısı verir.
