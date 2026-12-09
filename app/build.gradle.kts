plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.fangtianq.callsms"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.fangtianq.callsms"
        minSdk = 29
        targetSdk = 34
        versionCode = 9
        versionName = "1.1.7"
    }

    buildTypes {
        release {
            // 模块靠 META-INF/xposed 元数据加载，保守起见先不开混淆；
            // 若开启，proguard-rules.pro 已备好 keep 规则。
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 开源项目惯例：release 直接用 debug 签名（AGP 自动生成的本地 debug 密钥），
            // 让 CI 出的包免配置密钥、可直接安装；要正式签名时再换成自己的 signingConfig。
            signingConfig = signingConfigs.getByName("debug")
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
