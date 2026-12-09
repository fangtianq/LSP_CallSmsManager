plugins {
    id("com.android.application")
}

// 固定签名密钥：随仓库一起走，保证「本地打的包」和「CI 打的包」签名完全一致，
// 否则每个 GitHub runner 各自生成一份 debug keystore，每次发版都得卸载重装。
// 该 keystore 就是标准 debug key（alias/密码均为 android/androiddebugkey），
// 有效期到 2056 年；不涉及正式发布密钥，公开无额外风险。
// 文件缺失时（例如只 checkout 了部分源码）自动回退到 AGP 的 debug 签名。
val fixedKeystore = rootProject.file("keystore/ftq-callsms.jks")

android {
    namespace = "io.github.fangtianq.callsms"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.fangtianq.callsms"
        minSdk = 29
        targetSdk = 34
        versionCode = 12
        versionName = "1.1.10"
    }

    signingConfigs {
        if (fixedKeystore.exists()) {
            create("release") {
                storeFile = fixedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            // 模块靠 META-INF/xposed 元数据加载，保守起见先不开混淆；
            // 若开启，proguard-rules.pro 已备好 keep 规则。
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 用仓库内的固定 keystore 签名；没有就退回 debug（仅本地临时构建会出现）
            signingConfig = if (fixedKeystore.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // ProviderBridge / App 里用 BuildConfig.VERSION_NAME 记录模块版本，AGP 8 默认不再生成
    buildFeatures {
        buildConfig = true
    }

    // META-INF/xposed/* 必须完整进 APK，否则 LSPosed 认不出模块
    packaging {
        resources {
            merges += "META-INF/xposed/*"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // libxposed/api 102 官方 classes.jar（取自 api-102.0.0.aar），compileOnly：
    // 运行时由 LSPosed 框架提供，绝不能打进 APK。
    // 想改用仓库依赖时把下面一行换成：
    //   compileOnly("io.github.libxposed:api:102.0.0")
    compileOnly(files("libs/libxposed-api-102.jar"))

    implementation("androidx.appcompat:appcompat:1.6.1")
}
