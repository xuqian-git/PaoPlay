plugins {
    alias(libs.plugins.android.application)
}

// 认证身份资产只从本机目录注入，源码与 CI 构建都不带。
val localAuthenticationAssets = (providers.environmentVariable("PAOPLAY_AUTH_ASSETS_DIR").orNull
    ?: providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR").orNull)?.let { file(it).canonicalFile }

android {
    namespace = "com.paopao.play"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.paopao.play"
        minSdk = 28
        targetSdk = 37
        versionCode = 29
        versionName = "1.0.28"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    localAuthenticationAssets?.let { sourceSets.getByName("main").assets.srcDir(it) }

    signingConfigs {
        create("release") {
            val path = providers.environmentVariable("PAOPLAY_KEYSTORE_PATH").orNull
            if (path != null) {
                storeFile = file(path)
                storePassword = providers.environmentVariable("PAOPLAY_KEYSTORE_PASSWORD").getOrElse("")
                keyAlias = providers.environmentVariable("PAOPLAY_KEY_ALIAS").getOrElse("")
                keyPassword = providers.environmentVariable("PAOPLAY_KEY_PASSWORD").getOrElse("")
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
                ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
}
