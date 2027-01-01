// =============================================================================
// DiCore（迪核桌面）Android 极薄双层宿主应用模块构建配置
// 固定包名：cc.dicore.caros | 兼容跨度：minSdk 24 (DiLink 2.0) ~ targetSdk 34
// =============================================================================

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cc.dicore.caros"
    compileSdk = 34

    defaultConfig {
        // 严格固定比亚迪 DiCore 桌面应用包名
        applicationId = "cc.dicore.caros"
        minSdk = 24
        targetSdk = 34
        versionCode = 201
        versionName = "0.2.1"

        // 仅打包车机主流 64 位与 32 位 ARM 双架构动态库，严控含 12 主题高清壁纸的通用 APK 体积 <= 8.5 MB
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Release 签名配置：优先读取 GitHub Actions / 环境变量注入的正式签名证书，未配置时回退至调试证书以保障本地可编译验证
    signingConfigs {
        create("release") {
            val ksPath = System.getenv("DICORE_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("DICORE_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("DICORE_KEY_ALIAS") ?: "dicore"
                keyPassword = System.getenv("DICORE_KEY_PASSWORD") ?: ""
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // 开启 R8 代码瘦身与无用资源剔除，结合零膨胀原生视图保持极致小体积与低内存占用
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val releaseSign = signingConfigs.getByName("release")
            signingConfig = if (releaseSign.storeFile != null) {
                releaseSign
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    // 显式挂载 kotlin 源码目录以契合 Monorepo 目录规范
    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/kotlin")
        }
        getByName("test") {
            java.srcDirs("src/test/kotlin")
        }
    }

    // 关键兼容与性能红线：useLegacyPackaging = false 使 AGP 8.5.2 以未压缩 + 16KB ZIP 边界对齐方式封装 .so，
    // 与 Rust .cargo/config.toml 的 16KB ELF 段对齐共同满足 Android 15/16+ 平台加载规范
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// 确保 AGP 8.5+ 在执行 Robolectric L3 单元测试前已完成 assets/ 目录合并，使 context.assets 可直接读取 14 个内置插件
tasks.matching { it.name.startsWith("test") && it.name.endsWith("UnitTest") }.configureEach {
    dependsOn("mergeDebugAssets")
}

dependencies {
    // 生产运行期保持零臃肿第三方 UI 依赖，100% 采用原生轻量视图以确保 APK 远小于 6.5 MB 红线
    // L3 无头宿主组件测试依赖（JUnit 4 + Robolectric 模拟 API 24~34 视图事件与降级环境）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
}
