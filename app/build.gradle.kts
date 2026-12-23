import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.tn.onerefined"
    minSdk = 34
    targetSdk = 37
    versionCode = 5
    versionName = "v3.1.1"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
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
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    buildConfig = true
    viewBinding = true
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
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

configurations.configureEach {
  exclude(group = "androidx.core", module = "core")
  exclude(group = "androidx.core", module = "core-ktx")
  exclude(group = "androidx.customview", module = "customview")
  exclude(group = "androidx.coordinatorlayout", module = "coordinatorlayout")
  exclude(group = "androidx.drawerlayout", module = "drawerlayout")
  exclude(group = "androidx.viewpager", module = "viewpager")
  exclude(group = "androidx.viewpager2", module = "viewpager2")
  exclude(group = "androidx.appcompat", module = "appcompat")
  exclude(group = "androidx.fragment", module = "fragment")
  exclude(group = "androidx.preference", module = "preference")
  exclude(group = "androidx.recyclerview", module = "recyclerview")
  exclude(group = "androidx.slidingpanelayout", module = "slidingpanelayout")
  exclude(group = "androidx.swiperefreshlayout", module = "swiperefreshlayout")
  exclude(group = "com.google.android.material", module = "material")
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  compileOnly(libs.libxposed.api)

  // One UI 6 Design & SESL6 components (mirrored locally from tribalfs/oneui-design)
  implementation(libs.oneui.design)
  implementation(libs.oneui.icons)
  implementation(libs.sesl.core)
  implementation(libs.sesl.core.ktx)
  implementation(libs.sesl.fragment)
  implementation(libs.sesl.appcompat)
  implementation(libs.sesl.picker.basic)
  implementation(libs.sesl.picker.color)
  implementation(libs.sesl.preference)
  implementation(libs.sesl.recyclerview)
  implementation(libs.sesl.swiperefreshlayout)
  implementation(libs.sesl.apppickerview)
  implementation(libs.sesl.indexscroll)
  implementation(libs.sesl.material)
  implementation(libs.sesl.viewpager2)
  implementation(libs.sesl.drawerlayout)
  implementation(libs.sesl.slidingpanelayout)

  implementation(libs.androidx.activity.ktx)
  implementation(libs.androidx.fragment.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.play.services.mlkit.subject.segmentation)

  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
}
