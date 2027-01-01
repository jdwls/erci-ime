plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.erci.asr"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        // 只保留首发两个 ABI：arm64-v8a（真机）+ x86_64（模拟器验收）。
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // 引擎 .so 由 tools/sherpa 拷入，随 :asr 一起打包。
    sourceSets["main"].jniLibs.srcDirs("src/main/jniLibs")
    sourceSets["main"].assets.srcDirs("src/main/assets")
}

dependencies {
    // v0.1.69：共享只读上下文n-gram解码器（纯JVM），与键盘主进程映射同一80MB文件，不复制数据。
    implementation(project(":core-engine"))
    // M28 主模型归档仍为 tar.bz2，Android 无内置 bzip2；只加这一个 Apache-2.0 依赖。
    implementation("org.apache.commons:commons-compress:1.26.2")
    testImplementation("junit:junit:4.13.2")
    // JVM 单测需要真实 org.json 实现；Android 运行时由系统提供，不打进 APK。
    testImplementation("org.json:json:20240303")
}
