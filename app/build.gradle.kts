import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// 本机私有默认值（local.properties 不入库）。开源仓库里不含任何真实地址或密码。
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// buildConfigField 需要一个 Java 字符串字面量，地址里的 \ 和 " 必须转义，
// 否则 local.properties 里带特殊字符的 URL 会让生成的代码编译不过。
fun javaString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.dpadtv.client"

    buildToolsVersion = "37.0.0"

    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.dpadtv.client"
        minSdk = 26
        targetSdk = 37
        versionCode = localProps.getProperty("dpadtv.versionCode")?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: 104
        versionName = localProps.getProperty("dpadtv.versionName") ?.takeIf { it.isNotBlank() } ?: "1.3.1"
    }

    // release 签名从 local.properties 读（keystore 与密码都不入库）；
    // 没配置时退回未签名构建，不阻塞流水线
    val ksPath = localProps.getProperty("dpadtv.keystore")
    val ksStorePass = localProps.getProperty("dpadtv.storePassword")
    val ksKeyAlias = localProps.getProperty("dpadtv.keyAlias")
    val ksKeyPass = localProps.getProperty("dpadtv.keyPassword")
    val hasSigning = !ksPath.isNullOrBlank() && !ksStorePass.isNullOrBlank() &&
            !ksKeyAlias.isNullOrBlank() && !ksKeyPass.isNullOrBlank() &&
            rootProject.file(ksPath).exists()

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = rootProject.file(ksPath)
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    // 加 -Pdpadtv.release=true 构建就不带"测试版"字样；平时构建默认是测试版
    defaultConfig {
        buildConfigField(
            "boolean",
            "TEST_BUILD",
            if (project.findProperty("dpadtv.release") == "true") "false" else "true",
        )
    }

    // 更新检测地址：整个 API URL 都能从 local.properties 覆盖（便于指向自建服务/镜像），
    val updateApiUrl = localProps.getProperty("dpadtv.updateApiUrl")
        ?.takeIf { it.isNotBlank() }
        ?: "https://api.github.com/repos/AresCNZJ/DpadTV/releases/latest"

    defaultConfig {
        buildConfigField("String", "DEFAULT_URL", javaString(localProps.getProperty("dpadtv.defaultUrl") ?: ""))
        buildConfigField("String", "DEFAULT_PASSWORD", javaString(localProps.getProperty("dpadtv.defaultPassword") ?: ""))
        buildConfigField("String", "UPDATE_API_URL", javaString(updateApiUrl))
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(libs.annotation)
    implementation(libs.activity.ktx)
    implementation(libs.kotlinx.coroutines.android)
    // 原生播放：ExoPlayer 对 HLS 的容错远好于 MediaPlayer，H.265 取决于 SoC 硬解
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.ui)
    // 二维码生成（纯 Java，仅 core，不含 Android 集成包）
    implementation(libs.zxing.core)
    // Android TV 主屏幕：把本地观看历史发布成频道与「继续观看」节目
    implementation(libs.tvprovider)
}
