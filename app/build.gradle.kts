plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "site.yuyu.dshrun"
    compileSdk = 36

    defaultConfig {
        applicationId = "site.yuyu.dshrun"
        minSdk = 26
        targetSdk = 36
        // CI 注入 GITHUB_RUN_NUMBER 做 versionCode，保证每次构建都能覆盖安装
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toIntOrNull() ?: 1
        versionName = System.getenv("VERSION_NAME") ?: "1.0.${versionCode}"
    }

    // CI 注入的 keystore 路径；必须是「非空且文件真的存在」才算数。
    // 注意不能只判 null：env 设成空串时 file("") 会解析成项目目录（存在），会误判成有签名材料。
    val ksPath: String? = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    val hasKeystore: Boolean = ksPath != null && file(ksPath).isFile

    signingConfigs {
        if (hasKeystore) {
            create("release") {
                storeFile = file(ksPath!!)
                storeType = "PKCS12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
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
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("com.google.android.material:material:1.12.0")
}
