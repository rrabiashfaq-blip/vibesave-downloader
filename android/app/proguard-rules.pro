# Keep WebView JS bridge methods
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.yausername.** { *; }
-keep class com.google.android.gms.ads.** { *; }
