import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is read from firetv/keystore.properties (git-ignored; see keystore.properties.example).
// When the file is missing, assembleRelease still produces an unsigned APK so CI and clean clones build.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystoreProps.getProperty("storeFile")?.isNotBlank() == true

android {
    // Local-only bulb list with keys for debug builds: firetv/seed/bulbs.json is git-ignored.
    sourceSets.getByName("debug").assets.srcDir(rootProject.file("seed"))

    namespace = "com.shreyas.wizsync.tv"
    compileSdk = 36

    defaultConfig {
        // Not "com.shreyas.wizsync.tv": Fire OS 7 cached a placeholder tile for that id from an early build with a
        // vector icon, and the cache survives uninstall. A fresh id shows the real icon.
        applicationId = "com.shreyas.wizsync.firetv"
        minSdk = 25
        // Amazon Appstore: new submissions must target API 34 or higher (docs/appstore-checklist.md, section 1).
        // The owner's Fire OS 7 Stick is API 28, so targetSdk-gated behaviour changes do not apply there.
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        viewBinding = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("org.json:json:20240303")
}
