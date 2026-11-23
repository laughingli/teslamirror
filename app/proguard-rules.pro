-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**
