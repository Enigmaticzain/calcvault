# ============================================================
# CalcVault ProGuard / R8 Rules
# Aggressive obfuscation with robust keep rules for release builds
# ============================================================

# ─── Keep Application Entry Points & Components ──────────────
-keep class com.calcvault.CalcVaultApp { *; }
-keep class com.calcvault.CVApplication { *; }
-keep class com.calcvault.ui.calculator.CalculatorActivity { *; }
-keep class com.calcvault.ui.unlock.PassphraseActivity     { *; }
-keep class com.calcvault.ui.setup.FirstRunActivity        { *; }
-keep class com.calcvault.ui.main.MainVaultActivity        { *; }
-keep class com.calcvault.ui.main.DecoyActivity            { *; }
-keep class com.calcvault.ui.main.ShareReceiverActivity     { *; }
-keep class com.calcvault.ui.chat.ChatActivity             { *; }
-keep class com.calcvault.ui.call.CallActivity             { *; }
-keep class com.calcvault.ui.call.SimpleCallActivity       { *; }
-keep class com.calcvault.ui.listen.ListenTogetherActivity  { *; }
-keep class com.calcvault.ui.media.MediaActivity           { *; }
-keep class com.calcvault.ui.media.RecordingsActivity      { *; }
-keep class com.calcvault.ui.media.SnapCameraActivity      { *; }
-keep class com.calcvault.ui.media.VoiceRecorderActivity   { *; }
-keep class com.calcvault.ui.notes.NotesListActivity       { *; }
-keep class com.calcvault.ui.notes.NoteEditorActivity      { *; }
-keep class com.calcvault.ui.mood.MoodActivity             { *; }
-keep class com.calcvault.ui.browser.PrivateBrowserActivity { *; }
-keep class com.calcvault.ui.filters.FilterSettingsActivity { *; }
-keep class com.calcvault.ui.settings.SettingsActivity     { *; }
-keep class com.calcvault.ui.settings.CoupleThemeSettingsActivity { *; }
-keep class com.calcvault.ui.settings.NotificationSettingsActivity { *; }
-keep class com.calcvault.ui.settings.ScreenShareActivity  { *; }
-keep class com.calcvault.ui.settings.IncomingScreenShareLauncher { *; }
-keep class com.calcvault.ui.vault.VaultFilesActivity      { *; }
-keep class com.calcvault.watchtogether.WatchTogetherActivity { *; }
-keep class com.calcvault.house.DualCompanionHouseActivity { *; }
-keep class com.calcvault.activities.TriggerDebugActivity  { *; }

-keep class com.calcvault.service.ServerForegroundService { *; }
-keep class com.calcvault.service.BootReceiver             { *; }
-keep class com.calcvault.call.CallForegroundService       { *; }
-keep class com.calcvault.companion.CompanionBridgeService { *; }
-keep class com.calcvault.storage.UsbBroadcastReceiver     { *; }
-keep class com.calcvault.sync.MultiDeviceSyncService      { *; }

# ─── Keep Core Domain Packages ────────────────────────────────
-keep class com.calcvault.data.model.** { *; }
-keep class com.calcvault.data.db.** { *; }
-keep class * extends androidx.room.RoomDatabase
-keep class com.calcvault.messaging.** { *; }
-keep class com.calcvault.auth.** { *; }
-keep class com.calcvault.crypto.** { *; }
-keep class com.calcvault.storage.** { *; }
-keep class com.calcvault.network.** { *; }
-keep class com.calcvault.companion.** { *; }

# ─── Obfuscation Configuration ────────────────────────────────
-repackageclasses 'a'
-allowaccessmodification

# ─── Remove all debug logging ─────────────────────────────────
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

# ─── Attributes ───────────────────────────────────────────────
-renamesourcefileattribute ''
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,!SourceFile,!LineNumberTable

# ─── SQLCipher ───────────────────────────────────────────────
-keep class net.sqlcipher.** { *; }
-keep class net.sqlcipher.database.** { *; }

# ─── AndroidX Security & Biometric ────────────────────────────
-keep class androidx.security.crypto.** { *; }
-keep class androidx.biometric.** { *; }

# ─── Ktor & JVM Management Dontwarn ───────────────────────────
-dontwarn java.lang.management.**
-dontwarn io.ktor.**
-keep class io.ktor.** { *; }

# ─── Signal Protocol ──────────────────────────────────────────
-dontwarn org.signal.**
-keep class org.signal.** { *; }

# ─── WebRTC ──────────────────────────────────────────────────
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# ─── Lottie & Glide & Gson ────────────────────────────────────
-keep class com.airbnb.lottie.** { *; }
-keep class com.bumptech.glide.** { *; }
-keep class com.google.gson.** { *; }
