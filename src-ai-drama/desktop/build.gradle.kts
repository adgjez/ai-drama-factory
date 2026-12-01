plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    kotlin("plugin.compose")
    // ★F7：任务状态落盘用 @Serializable（kotlinx.serialization 编译器插件，与 core-engine 同版本）
    kotlin("plugin.serialization")
}

group = "com.dramafactory"
version = "1.4.10-desktop"

// ★与 core-engine 对齐：Java 17 工具链（JDK11+ API 可用性一致）
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

val ktorVer = "2.3.12"

dependencies {
    implementation(project(":core-engine"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    // core-engine 依赖 ktor（AgnesProvider/DeepSeekProvider 用 HttpClient）
    implementation("io.ktor:ktor-client-core:$ktorVer")
    implementation("io.ktor:ktor-client-okhttp:$ktorVer")
    implementation("io.ktor:ktor-client-content-negotiation:$ktorVer")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVer")
    // ★F7：任务状态落盘（@Serializable DTO → kotlinx-serialization-json，与 core-engine 同版本）
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // 测试
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

compose.desktop {
    application {
        mainClass = "com.dramafactory.desktop.MainKt"
        nativeDistributions {
            modules("java.sql")
            packageName = "AIDramaFactory"
            packageVersion = "1.4.10"
        }
    }
}
