# Preserve exact line numbers for readable crash diagnostics
-keepattributes SourceFile,LineNumberTable
-keepattributes *Annotation*

# Keep all JavaScriptInterface bridge classes and methods intact for WebView
-keepattributes JavascriptInterface
-keepclassmembers class com.example.ToonSeJsBridge {
    @android.webkit.JavascriptInterface <methods>;
    public *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.example.SavedMediaResult { *; }

# Keep MediaCodec / FileProvider / WebView essentials
-keep class androidx.core.content.FileProvider { *; }
-dontwarn android.webkit.**
