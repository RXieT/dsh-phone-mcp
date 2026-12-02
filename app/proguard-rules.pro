# Conscrypt's pre-Lollipop socket adapters reference platform classes absent on minSdk 26.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl

# Background virtual display privileged process (Shizuku UserService & app_process over ADB/root).
-keep class io.github.ccch1mneyyy.dsh_app.phone.background.** { *; }

# Independent Shizuku service and self-ADB/app_process command entry points.
-keep class io.github.ccch1mneyyy.dsh_app.phone.shell.** { *; }
-keep class io.github.ccch1mneyyy.dsh_app.diagnostics.** { *; }

# Bouncy Castle & Conscrypt / libadb-android reflective lookups.
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.openssl.** { *; }
-keep class org.conscrypt.** { *; }
-keep class io.github.muntashirakon.adb.** { *; }
