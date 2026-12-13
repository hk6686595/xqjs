import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.xq.assist"
    compileSdk = 36

    // MantleDB 云端统计的命名空间/密钥从 local.properties（不入库）或环境变量注入；
    // 未配置时为空串，App 仅做本机记录，设置页提示「未配置密钥」。
    // 注意：不能写 java.util.Properties()，Gradle Kotlin DSL 的 java 扩展访问器会遮蔽包前缀。
    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun mantleValue(name: String, env: String): String =
        (localProps.getProperty(name) ?: System.getenv(env) ?: "")
            .trim().removeSurrounding("\"")
    val mantleNamespace = mantleValue("mantle.namespace", "MANTLE_NAMESPACE")
    val mantleKey = mantleValue("mantle.key", "MANTLE_KEY")

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.xq.assist"
        minSdk = 29
        targetSdk = 36
        versionCode = 67
        versionName = "0.12.0"

        buildConfigField("String", "MANTLE_NAMESPACE", "\"$mantleNamespace\"")
        buildConfigField("String", "MANTLE_KEY", "\"$mantleKey\"")

        ndk {
            // 真机 arm64；雷电模拟器 x86_64（用于开发期联调）
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                // 象眼内核是 2004-2012 年的代码，关掉新标准的严格检查，
                // 具体告警抑制在 CMakeLists 里用 -w 处理。
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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

dependencies {
    // 规则内核（Rules/Fen/Iccs/Notation）是纯 Kotlin 逻辑，跑在 JVM 上即可，
    // 不需要 Robolectric 或设备。
    testImplementation("junit:junit:4.13.2")
}
