# index.html calls these by name through window.FirestickBridge
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
