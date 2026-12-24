plugins {
  id("com.android.application") version "9.1.1"
}

android {
  namespace = "dev.apksim.credentials"
  compileSdk = 36

  defaultConfig {
    applicationId = "dev.apksim.credentials"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }

  // The androidx library alone, and with its Play services half, which most apps add.
  flavorDimensions += "provider"
  productFlavors {
    create("plain") { dimension = "provider" }
    create("play") { dimension = "provider" }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "rules.pro")
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("androidx.credentials:credentials:1.6.0")
  implementation("com.google.android.libraries.identity.googleid:googleid:1.1.0")
  "playImplementation"("androidx.credentials:credentials-play-services-auth:1.6.0")
}
