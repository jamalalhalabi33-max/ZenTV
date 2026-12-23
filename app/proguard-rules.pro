# ZenTV R8 / ProGuard release rules (surgical keeps; preserves shrinking & dead-code elimination)

# Keep JNI native method entrypoints (Stalkerhek Rust engine, Jellyfin Media3 FFmpeg decoder & platform classes)
-keep class com.stalkerhek.tv.engine.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Jellyfin Media3 FFmpeg audio decoder (native JNI + dynamic/reflection instantiation)
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class org.jellyfin.media3.** { *; }

# Media3 / ExoPlayer classes instantiated by name or via XML PlayerView
-keepclassmembers class androidx.media3.** {
    public <init>(...);
}

# Custom XML-inflated views & LayoutManagers referenced in res/layout/*.xml
-keep class com.example.ui.view.ZenRiveSwitchView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.example.ui.view.ZenSpringSwitch {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.example.ui.util.AdaptiveSquircleLogoLayout {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.example.ui.util.CenteredCategoryBarLayout {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.example.ui.util.TvGridLayoutManager {
    public <init>(...);
}
-keep class com.example.ui.util.TvLinearLayoutManager {
    public <init>(...);
}

# Coil & AndroidSVG classes used for channel/team SVG & raster image decoding
-keep class com.caverock.androidsvg.SVG { *; }
-keep class com.caverock.androidsvg.PreserveAspectRatio { *; }
-dontwarn com.caverock.androidsvg.**

# OkHttp / Okio optional JDK/Conscrypt/BouncyCastle platform hooks not present on Android
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Strip verbose/debug/info logs from release bytecode to save DEX size and runtime CPU
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
