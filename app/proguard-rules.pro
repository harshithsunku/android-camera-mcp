# Keep protocol / reflection if minify is later enabled
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}