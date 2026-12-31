import java.time.DateTimeException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 发布版本统一使用 8 位日期（YYYY.MM.DD）作为 Git Tag：
// - Android versionName = YYYY.MM.DD
// - Android versionCode = YYYYMMDD（保留未来向 9 位 YYYYMMDDN 演进的空间）
// 未传 -PreleaseTag 时仅用于本地 Debug 构建：versionCode = 2，versionName = "dev"。
val releaseTag: String? = providers.gradleProperty("releaseTag").orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }

val releaseTagPattern = Regex("^20\\d{2}\\.\\d{2}\\.\\d{2}$")
val releaseTagDateFormatter = DateTimeFormatter.ofPattern("uuuu.MM.dd")
    .withResolverStyle(ResolverStyle.STRICT)

val releaseDate: LocalDate? = releaseTag?.let { tag ->
    if (!releaseTagPattern.matches(tag)) {
        throw GradleException(
            "Invalid -PreleaseTag \"$tag\": expected YYYY.MM.DD (year 20xx), " +
                "for example -PreleaseTag=2026.12.26",
        )
    }
    try {
        LocalDate.parse(tag, releaseTagDateFormatter)
    } catch (e: DateTimeException) {
        throw GradleException(
            "Invalid -PreleaseTag \"$tag\": not a real calendar date; " +
                "expected YYYY.MM.DD, for example -PreleaseTag=2026.12.26",
            e,
        )
    }
}

val releaseVersionCode: Int? = releaseDate?.let { date ->
    date.year * 10000 + date.monthValue * 100 + date.dayOfMonth
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun resolveSigningValue(propKey: String, envKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProperties.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseStoreFilePath = resolveSigningValue("storeFile", "RELEASE_KEYSTORE_PATH")
val releaseStorePassword = resolveSigningValue("storePassword", "RELEASE_STORE_PASSWORD")
val releaseKeyAlias = resolveSigningValue("keyAlias", "RELEASE_KEY_ALIAS")
val releaseKeyPassword = resolveSigningValue("keyPassword", "RELEASE_KEY_PASSWORD")
val hasReleaseSigning =
    releaseStoreFilePath != null &&
        releaseStorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null &&
        rootProject.file(releaseStoreFilePath).isFile

android {
    namespace = "com.livetv.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.livetv.android"
        minSdk = 28
        targetSdk = 34
        versionCode = releaseVersionCode ?: 2
        versionName = releaseTag ?: "dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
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
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        // Debug 专用入口（CCTV WebView 原型）需要 BuildConfig.DEBUG 门控
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.dynamicanimation:dynamicanimation-ktx:1.1.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-database:1.4.1")
    implementation("androidx.media3:media3-datasource:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    // 端侧中文广告语音关键词唤醒（KWS）：官方 v2.0.3 Android AAR 未托管在 Maven Central，随 libs/ 引入并配合 arm64-v8a 分包控制体积
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))

    // 纯 JVM 单元测试（app/src/test）；不引入模拟器/仪器测试依赖
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.6.4")
    // Android 的 android.jar 里 org.json.* 只是抛 "not mocked" 的 Stub，
    // 纯 JVM 单测必须引入真实实现，否则 ChannelJsonParser 无法被测试。
    testImplementation("org.json:json:20231013")

    // 仪器化集成测试（app/src/androidTest）：仅官方 androidx.test 三件套，不引入第三方 HTTP/TLS/Mock 库
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

// 发布打包任务的守卫：只挂到发布产物任务，不挂 preReleaseBuild / 顶层配置期，
// 保证本地 assembleDebug、test、lint 与 IDE Sync 在不传 -PreleaseTag 时不受影响。
val verifyReleaseTag = tasks.register("verifyReleaseTag") {
    val tag = releaseTag
    doLast {
        if (tag == null) {
            throw GradleException(
                "Release builds require -PreleaseTag in YYYY.MM.DD format. " +
                    "Example: ./gradlew -PreleaseTag=2026.12.26 assembleRelease",
            )
        }
    }
}

tasks.matching {
    it.name in setOf("assembleRelease", "bundleRelease", "packageRelease")
}.configureEach {
    dependsOn(verifyReleaseTag)
}
