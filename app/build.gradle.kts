plugins {
    alias(libs.plugins.android.application)
}

android {

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    namespace = "com.example.carapp"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.carapp"
        minSdk = 26
        // Android 17 (API 37) 起 targetSdk ≥ 37 的应用默认禁止访问局域网，
        // 需 ACCESS_LOCAL_NETWORK 并运行时申请。降到 36 可继续访问 10.x/192.168.x 后端
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.sceneview)
    // 视频：ExoPlayer 直拉 K230 的 RTSP，走独立链路，不再和 /cmd_vel 抢同一条 TCP
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.rtsp)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 开源虚拟摇杆（横屏控制用）。该库最新发布版本为 1.10.1，1.10.2 并未在 JCenter/Maven Central 发布过
    implementation("io.github.controlwear:virtualjoystick:1.10.1")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}