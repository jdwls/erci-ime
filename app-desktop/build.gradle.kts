plugins {
    // 版本全部由根项目 build.gradle.kts 提供（apply false），此处不能再写 version。
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // 协议内核：加密/帧/握手/分块等一律走 :core-protocol（ADR §2.9）
    implementation(project(":core-protocol"))
    implementation(project(":core-account-link"))

    // Compose Desktop（ADR §2.1）
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    // 协程与序列化
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")

    // Ktor 3.0.3（CIO）：WS /v1/ws 文本帧 + POST /v1/blob 二进制分块，同端口承载
    implementation("io.ktor:ktor-server-cio:3.0.3")
    implementation("io.ktor:ktor-server-websockets:3.0.3")
    implementation("io.ktor:ktor-client-cio:3.0.3")
    implementation("io.ktor:ktor-client-websockets:3.0.3")
    implementation("io.ktor:ktor-client-content-negotiation:3.0.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.3")

    // 发现：mDNS + UDP 广播
    implementation("org.jmdns:jmdns:3.5.8")

    // Windows DPAPI（KeyProtector）与平台能力
    implementation("net.java.dev.jna:jna:5.14.0")
    implementation("net.java.dev.jna:jna-platform:5.14.0")

    // 日志：JmDNS/Ktor 用 slf4j，绑定到「无输出」，日志统一走 java.util.logging
    implementation("org.slf4j:slf4j-nop:2.0.16")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5:2.0.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("com.erci.link.MainKt")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("java.awt.headless", "true")
    // 实测 Gradle 的 JUnit Platform 扫描会连不叫 *Test 的类一起发现：性能基线类必须显式排除，走独立的 perfBaseline 任务
    filter {
        excludeTestsMatching("com.erci.link.PerformanceBaseline")
    }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
    }
}

// 打包按 ADR §2.1 走 `jpackage --type app-image`（见 tools/ 与交付说明），
// 因此这里只用 compose 的依赖，不启用 compose.desktop.application（会与 application 插件的 run 任务冲突）。

// M5 收尾：本机 127.0.0.1 回环性能基线，单独成任务（已在 tasks.test 里显式排除，不进日常 test）。
// 运行：.\gradlew.bat :app-desktop:perfBaseline   → 报告写到 app-desktop/build/benchmarks/loopback-baseline.json
val perfSourceSet = sourceSets["test"]
tasks.register<org.gradle.api.tasks.testing.Test>("perfBaseline") {
    group = "verification"
    description = "本机回环性能基线（配对 / 剪贴板端到端 / 10MB+50MB 传输），不做硬时延门禁"
    testClassesDirs = perfSourceSet.output.classesDirs
    classpath = perfSourceSet.runtimeClasspath
    useJUnitPlatform()
    filter {
        includeTestsMatching("com.erci.link.PerformanceBaseline")
    }
    systemProperty("java.awt.headless", "true")
    systemProperty("erci.bench.out", layout.buildDirectory.file("benchmarks/loopback-baseline.json").get().asFile.absolutePath)
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}
