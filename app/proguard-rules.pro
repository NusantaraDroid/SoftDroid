-dontobfuscate
# Pustaka ADB/TLS memakai refleksi.
-keep class io.github.muntashirakon.** { *; }
-keep class org.conscrypt.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class android.sun.** { *; }
# Dipanggil lewat JNI.
-keep class id.web.azx.softdroid.core.Native { *; }
# Kelas opsional yang tidak ada di Android.
-ignorewarnings
-keep class com.android.tools.smali.** { *; }
-keep class com.reandroid.** { *; }
-keep class com.android.apksig.** { *; }
