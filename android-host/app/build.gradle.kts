// =============================================================================
// DiCore（迪核桌面）Android 极薄双层宿主应用模块构建配置
// 固定包名：cc.dicore.caros | 兼容跨度：minSdk 24 (DiLink 2.0) ~ targetSdk 30 (DiLink 4.0 5G 深度适配)
// 双包架构：bydDirect（车机免拦截直装版，零 HOME 类别） & standardLauncher（标准 HOME 桌面版）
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
        // 对齐小迪原版 targetSdk=30，规避 DiLink 4.0 (Android 10) 高 targetSdk 隐藏 API 反射与后台拉起限制
        targetSdk = 30
        versionCode = 202
        versionName = "0.2.2"

        // 仅打包车机主流 64 位与 32 位 ARM 双架构动态库，严控含 12 主题高清壁纸的通用 APK 体积 <= 8.5 MB
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 开启 BuildConfig 生成以向双 Flavor 注入 BYD_DIRECT_INSTALL 编译期常量
    buildFeatures {
        buildConfig = true
    }

    // 定义安装模式维度：分别构建宋PLUS DM-i 免拦截直装版与标准系统 HOME 桌面版
    flavorDimensions += "installMode"
    productFlavors {
        create("bydDirect") {
            dimension = "installMode"
            // 比亚迪车机直装免拦截版：主清单彻底剥离 HOME / HOME_ONLY 类别，绕过 PackageInstaller 桌面类应用硬拦截
            buildConfigField("boolean", "BYD_DIRECT_INSTALL", "true")
        }
        create("standardLauncher") {
            dimension = "installMode"
            // 标准系统桌面版：通过 src/standardLauncher/AndroidManifest.xml 叠加 HOME 桌面启动器意图
            buildConfigField("boolean", "BYD_DIRECT_INSTALL", "false")
        }
    }

    // Release 签名配置：优先读取环境变量/CI Secret 注入证书，未指定时默认使用仓库持久化证书 keystore/dicore-release.p12，
    // 确保比亚迪宋PLUS DM-i 车主后续下载新版本 APK 可直接覆盖安装升级，保留全部插件与个性化配置
    signingConfigs {
        create("release") {
            val envKsPath = System.getenv("DICORE_KEYSTORE_PATH")
            val persistentKs = rootProject.file("keystore/dicore-release.p12")
            val resolvedKs = when {
                !envKsPath.isNullOrBlank() && file(envKsPath).exists() -> file(envKsPath)
                persistentKs.exists() -> persistentKs
                else -> null
            }
            if (resolvedKs != null) {
                storeFile = resolvedKs
                storePassword = System.getenv("DICORE_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
                    ?: "dicore_os_release_2027"
                keyAlias = System.getenv("DICORE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
                    ?: "dicore_caros"
                keyPassword = System.getenv("DICORE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
                    ?: "dicore_os_release_2027"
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

// 确保 AGP 8.5+ 在执行双 Flavor Robolectric L3 单元测试前已完成对应变体的 assets/ 目录合并，使 context.assets 可直接读取 14 个内置插件
tasks.matching { it.name == "testBydDirectDebugUnitTest" }.configureEach {
    dependsOn("mergeBydDirectDebugAssets")
}
tasks.matching { it.name == "testStandardLauncherDebugUnitTest" }.configureEach {
    dependsOn("mergeStandardLauncherDebugAssets")
}
// 注册双 Flavor 聚合单测入口，兼容 ./gradlew testDebugUnitTest 一键同时验证直装版与标准桌面版
tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "同时执行 bydDirect 与 standardLauncher 双 Flavor Debug Robolectric L3 单元测试"
    dependsOn("testBydDirectDebugUnitTest", "testStandardLauncherDebugUnitTest")
}

dependencies {
    // 生产运行期保持零臃肿第三方 UI 依赖，100% 采用原生轻量视图以确保 APK 远小于 6.5 MB 红线
    // L3 无头宿主组件测试依赖（JUnit 4 + Robolectric 模拟 API 24~34 视图事件与降级环境）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
}
