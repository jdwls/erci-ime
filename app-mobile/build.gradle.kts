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
        versionCode = 1
        versionName = "0.1.0"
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
    // M3 语音：:asr 提供 AIDL 与 AsrService（android:process=":asr"），主进程只绑定不加载模型。
    implementation(project(":asr"))
}
