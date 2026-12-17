# TodayLink R8 rules（1.5.4 起 release 开启 minify/shrinkResources）
# 原则：保留「按名字反射/序列化」的入口，其余尽量让 R8 裁剪。

# ---------- kotlinx.serialization ----------
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.todaylink.app.**$$serializer { *; }
-keepclassmembers class com.todaylink.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.todaylink.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---------- 网络 / 序列化实体 ----------
-keep class com.todaylink.app.data.** { *; }
-keep class com.todaylink.app.net.** { *; }

# ---------- OkHttp / Okio ----------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---------- Room ----------
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# ---------- 高德地图 / 定位（含反射入口） ----------
-keep class com.amap.api.** { *; }
-keep class com.autonavi.** { *; }
-keep class com.loc.** { *; }
-dontwarn com.amap.api.**
-dontwarn com.autonavi.**

# ---------- 系统反射/隐藏 API ----------
-keep class android.media.session.** { *; }
-keep class android.app.usage.** { *; }

# ---------- 正式包剥离日志 ----------
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

-dontwarn org.jetbrains.annotations.**
