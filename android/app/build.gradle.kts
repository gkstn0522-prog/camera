plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 웹 화면(gaze 폴더)을 앱 안에 그대로 넣어요. 브라우저용 인식 엔진(wasm)은 앱에선 안 써서 뺍니다.
val webAssets = layout.buildDirectory.dir("webassets")
val copyWeb by tasks.registering(Copy::class) {
    from(rootProject.file("../gaze")) {
        exclude("lib/wasm/**")
        into("gaze")
    }
    from(rootProject.file("../games")) {
        into("games")
    }
    into(webAssets)
}

android {
    namespace = "com.funapp.gazeheatmap"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.funapp.gazeheatmap"
        minSdk = 26
        targetSdk = 34
        // GitHub에서 빌드할 때마다 번호가 올라가요 → 앱이 새 버전을 알아챌 수 있어요
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.$build"
    }

    signingConfigs {
        create("fun") {
            // 재미용 앱이라 저장소에 둔 키로 서명해요. 같은 키라서 새 버전을 덮어 설치할 수 있어요.
            storeFile = file("gaze.jks")
            storePassword = "gazeheatmap"
            keyAlias = "gaze"
            keyPassword = "gazeheatmap"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fun")
        }
        debug {
            signingConfig = signingConfigs.getByName("fun")
        }
    }

    sourceSets["main"].assets.srcDir(webAssets)

    androidResources {
        noCompress += "task"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.named("preBuild") { dependsOn(copyWeb) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
}
