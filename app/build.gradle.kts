plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.helper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.helper"
        minSdk = 26
        targetSdk = 34
        versionCode = 1086
        versionName = "1.086"
    }

    signingConfigs {
        create("release") {
            // 서명 정보는 저장소에 두지 않고 환경변수로만 주입한다.
            // KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS 를 설정해야 서명된다.
            val ksPath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/release.keystore"
            val ksFile = file(ksPath)
            val ksPass = System.getenv("KEYSTORE_PASSWORD") ?: ""
            if (ksFile.exists() && ksPass.isNotEmpty()) {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = System.getenv("KEY_ALIAS") ?: "ooxoo"
                keyPassword = System.getenv("KEY_PASSWORD") ?: ksPass
            }
        }
    }

    buildTypes {
        debug {
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = false
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // 🔥🔥🔥 OpenCV 추가 (필수!)
    implementation("com.quickbirdstudios:opencv:4.5.3.0")
}
