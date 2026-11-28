# 保留泛型签名与注解（Gson / Room / Coroutines 必需）
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod

# Gson 序列化/反序列化模型（含脱敏摘要、枚举与本地存储模型）
-keep class io.github.casht1314.mimibridge.storage.SyncSummary { *; }
-keep class io.github.casht1314.mimibridge.storage.MetricSyncCount { *; }
-keep class io.github.casht1314.mimibridge.storage.SyncStatus { *; }
-keep class io.github.casht1314.mimibridge.storage.SyncInterval { *; }
-keep class io.github.casht1314.mimibridge.cloud.XiaomiCredentials { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Room Entity / DAO / Database 及其 KSP 生成实现类
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class io.github.casht1314.mimibridge.storage.SyncStateDatabase_Impl { *; }
-keep class io.github.casht1314.mimibridge.storage.SyncStateDao_Impl { *; }

# WorkManager Worker 反射构造
-keep class io.github.casht1314.mimibridge.sync.SyncWorker { *; }

# Health Connect SDK
-keep class androidx.health.connect.** { *; }
-dontwarn androidx.health.connect.**

# OkHttp / Okio 可选平台依赖告警抑制
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
