plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.erci.ime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.erci.ime"
        minSdk = 26
        targetSdk = 35
        // M42 起每次发布同步递增：versionName 为对外语义版本，versionCode 单调整数。
        versionCode = 1052
        versionName = "0.1.52"
    }

    /**
     * M27：真机与模拟器分开打包，每个变体只装一种 ABI 的语音 native 库。
     * :asr 的 AAR 仍带两套库，最终由 app 的 abiFilters 在打包阶段裁剪；
     * 不再生成同时含 arm64-v8a 与 x86_64 的通用 APK。
     */
    flavorDimensions += "abiTarget"
    productFlavors {
        create("device") {
            dimension = "abiTarget"
            ndk {
                abiFilters.clear()
                abiFilters += "arm64-v8a"
            }
        }
        create("emulator") {
            dimension = "abiTarget"
            ndk {
                abiFilters.clear()
                abiFilters += "x86_64"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":core-engine"))
    implementation(project(":core-account-link"))
    // M3 语音：:asr 提供 AIDL 与 AsrService（android:process=":asr"），主进程只绑定不加载模型。
    implementation(project(":asr"))
}
