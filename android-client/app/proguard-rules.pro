# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-keepclassmembers class okhttp3.internal.** { *; }

# org.json (Android platformunda mevcut)
-keep class org.json.** { *; }

# Erişilebilirlik servisi manifestten yansıtılarak yüklenir.
-keep class com.swifttranslate.service.SwiftTranslateAccessibilityService { *; }
