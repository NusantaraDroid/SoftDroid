plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}
// Modul unduhan: tidak ikut APK utama, harus ditandatangani dengan kunci yang sama.
android {
  namespace = "id.web.azx.apktools"
  compileSdk = 35
  defaultConfig { applicationId = "id.web.azx.apktools"; minSdk = 26; targetSdk = 35; versionCode = 1; versionName = "1" }
  signingConfigs {
    create("release") {
      val ks = System.getenv("SOFTDROID_STORE") ?: "keystore.jks"
      val pass = System.getenv("SOFTDROID_PASS") ?: ""
      if (pass.isNotEmpty() && File(ks).exists()) {
        storeFile = File(ks); storePassword = pass; keyPassword = pass
        keyAlias = System.getenv("SOFTDROID_ALIAS") ?: "nsfile"
      } else initWith(signingConfigs.getByName("debug"))
    }
  }
  buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("release") } }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
  lint { checkReleaseBuilds = false }
  packaging { resources { excludes += setOf("META-INF/versions/**", "META-INF/LICENSE*", "META-INF/NOTICE*") } }
}
dependencies {
  implementation("com.android.tools.smali:smali:3.0.9")
  implementation("com.android.tools.smali:smali-baksmali:3.0.9")
  implementation("com.android.tools.build:apksig:8.7.3")
  implementation("io.github.reandroid:ARSCLib:1.3.8")
}
