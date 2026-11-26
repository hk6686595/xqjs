plugins {
    id("com.android.application")
}

android {
    namespace = "com.xq.assist"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xq.assist"
        minSdk = 29
        targetSdk = 36
        versionCode = 11
        versionName = "0.3.6"

        ndk {
            // 真机 arm64；雷电模拟器 x86_64（用于开发期联调）
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // 引擎是直接 exec 的可执行文件，必须解压到 nativeLibraryDir
            useLegacyPackaging = true
        }
    }
}
