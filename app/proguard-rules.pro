# ============================================================
# CalcVault ProGuard Rules
# Aggressive obfuscation — makes reverse engineering very hard
# ============================================================

# R8 full mode still hard-fails on references to JVM-only classes (e.g. Ktor's
# java.lang.management debug detector) even when -dontwarn matches them.
-ignorewarnings

# ─── Keep application entry points ──────────────────────────
-keep class com.calcvault.ui.calculator.CalculatorActivity { *; }
-keep class com.calcvault.ui.unlock.PassphraseActivity     { *; }
-keep class com.calcvault.ui.main.MainVaultActivity        { *; }
-keep class com.calcvault.ui.main.DecoyActivity            { *; }
-keep class com.calcvault.storage.UsbBroadcastReceiver     { *; }

# ─── Obfuscate everything else aggressively ─────────────────
-repackageclasses 'a'
-allowaccessmodification
-overloadaggressively

# ─── Remove all logging (strip Log.d, Log.e, etc.) ──────────
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

# ─── Strip SourceFile and line numbers from stack traces ────
-renamesourcefileattribute ''
-keepattributes !SourceFile,!LineNumberTable

# ─── SQLCipher ───────────────────────────────────────────────
-keep class net.sqlcipher.** { *; }
-keep class net.sqlcipher.database.** { *; }

# ─── AndroidX Security ───────────────────────────────────────
-keep class androidx.security.crypto.** { *; }

# ─── Biometric ───────────────────────────────────────────────
-keep class androidx.biometric.** { *; }

# ─── Kotlin metadata (needed for reflection-safe code) ───────
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses,EnclosingMethod

# ─── WebRTC ──────────────────────────────────────────────────
-keep class org.webrtc.** { *; }
-keep class org.webrtc.Environment { *; }
-keep class org.webrtc.Environment$Builder { *; }
-keep class org.webrtc.PeerConnectionFactory$Builder { *; }
-dontwarn org.webrtc.**

# ─── Lottie ──────────────────────────────────────────────────
-keep class com.airbnb.lottie.** { *; }

# ─── Missing JVM-only classes pulled in transitively ────────
# Ktor's IntellijIdeaDebugDetector references java.lang.management, which does
# not exist on Android and is only reachable in a debugger/JVM context.
-dontwarn java.lang.management.**
-dontwarn java.awt.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**

# ─── Ktor ───────────────────────────────────────────────────
-dontwarn io.ktor.**
-keep class io.ktor.util.debug.** { *; }
-keep class io.ktor.serialization.gson.** { *; }

# ─── Gson (reflection based model serialization) ────────────
-keep class com.google.gson.** { *; }
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keepclassmembers class * {
    @com.google.gson.annotations.Expose <fields>;
}

# ─── Room + SQLCipher generated code ────────────────────────
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep class androidx.room.RoomDatabase { *; }
-keep class com.calcvault.data.db.** { *; }

# ─── libsignal ──────────────────────────────────────────────
-keep class org.signal.libsignal.** { *; }
-keep class org.whispersystems.** { *; }
-dontwarn org.signal.libsignal.**

# ─── Glide / ZXing / barcode scanner ────────────────────────
-keep class com.bumptech.glide.** { *; }
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }

# ─── Ktor client/server at runtime ──────────────────────────
-keepclassmembers class io.ktor.** { volatile <fields>; }
