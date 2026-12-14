# CrossSend ProGuard / R8 Rules

# Room Database
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keepclassmembers class * {
    @androidx.room.* <methods>;
}
-dontwarn androidx.room.paging.**

# Jsoup
-keeppackagenames org.jsoup.nodes
-dontwarn org.jsoup.**

# PdfBox-Android & BouncyCastle (minimal keeps for resource loading, PDDocument, text stripping, font metrics)
-keep class com.tom_roush.pdfbox.android.PDFBoxResourceLoader { *; }
-keep class com.tom_roush.pdfbox.pdmodel.PDDocument { *; }
-keep class com.tom_roush.pdfbox.text.PDFTextStripper { *; }
-keep class com.tom_roush.pdfbox.pdmodel.font.** { *; }
-keep class com.tom_roush.fontbox.afm.** { *; }
-keep class com.tom_roush.fontbox.cmap.** { *; }
-dontwarn com.tom_roush.**
-dontwarn org.bouncycastle.**

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# Strip verbose, debug, and info logs in release builds (preserve Log.w / Log.e)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
-assumenosideeffects class com.crosssend.app.util.SafeLogger {
    public static void d(...);
    public void d(...);
}
