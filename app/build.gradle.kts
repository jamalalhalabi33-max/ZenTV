plugins {
  alias(libs.plugins.android.application)
  // alias(libs.plugins.kotlin.compose)
  // alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

android {
  val isZenLogBuild = (project.findProperty("zenLog") as String?)?.toBoolean() == true

  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.zen.tv"
    if (isZenLogBuild) {
      applicationIdSuffix = ".log"
    }
    minSdk = 24
    targetSdk = 36
    versionCode = (project.findProperty("versionCodeOverride") as String?)?.toIntOrNull() ?: 1
    versionName = (project.findProperty("versionNameOverride") as String?)?.takeIf { it.isNotBlank() } ?: "1.0"
    buildConfigField("boolean", "RUST_BACKEND_ENABLED", "false")
    buildConfigField("boolean", "LOG_EDITION", if (isZenLogBuild) "true" else "false")

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  if (isZenLogBuild) {
    sourceSets.getByName("debug").res.srcDirs("src/log/res")
    sourceSets.getByName("release").res.srcDirs("src/log/res")
  }

  // Keep signingConfigs intact for debug and release APK/AAB packaging.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      ndk {
        abiFilters += listOf("armeabi-v7a", "arm64-v8a")
      }
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = false
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
}

// APK Size & TV Optimization: Only lightweight, high-performance dependencies needed for ZenTV
dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
  implementation(libs.google.material)
  implementation(libs.androidx.recyclerview)
  // implementation(libs.androidx.leanback)
  implementation(libs.androidx.paging.runtime.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.okhttp)
  implementation(libs.coil)
  implementation(libs.coil.svg)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.exoplayer.hls)
  implementation(libs.androidx.media3.exoplayer.dash)
  implementation(libs.androidx.media3.exoplayer.rtsp)
  implementation(libs.androidx.media3.datasource.okhttp)
  implementation(libs.androidx.media3.ui)
  implementation(libs.jellyfin.media3.ffmpeg)
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.firebase.ai)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
}
