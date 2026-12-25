# Add project specific ProGuard rules here.

# Keep Room entity and DAO implementations
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**
-keep class com.sky.browser.data.model.** { *; }
-keep class com.sky.browser.browser.** { *; }

# WebKit / JavaScript Interfaces
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Preserve Line Numbers for Crash Reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

