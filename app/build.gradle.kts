plugins {
    id("com.android.application")
}

android {
    namespace = "com.pokec.overlay"

    compileSdk {
        version = release(36)
    }

    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.pokec.overlay"
        minSdk = 29
        targetSdk = 36
        versionCode = 14
        versionName = "1.0"

        ndk {
            // Phase 1 只面向 arm64 真机；不提供模拟器 ABI。
            abiFilters.add("arm64-v8a")
            debugSymbolLevel = "none"
        }

        externalNativeBuild {
            cmake {
                arguments.add("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildTypes {
        getByName("release") {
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

    buildFeatures {
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    // Phase 0/1 不引入第三方 Kotlin/AndroidX 依赖：Framework + Kotlin 标准库 + 自建 native。
    // 后续按需加入：
    // implementation("androidx.core:core-ktx:1.19.1")
    // implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
}
