plugins {
    // 版本由根项目 build.gradle.kts 的 kotlin.android 2.0.21 提供（同一个 kotlin-gradle-plugin 已在 classpath 上），
    // 此处不能再写 version，否则 Gradle 会报 "already on the classpath with an unknown version"。
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
