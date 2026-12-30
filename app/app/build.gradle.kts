import java.util.Properties

plugins {
    id("com.android.application") apply true
    id("org.jetbrains.kotlin.android") apply true
}

// v3.9.34 レビュー第1回修正 (subtask 1515、指摘5): バージョンの参照元を
// リポジトリ直下の version.properties へ一本化する。build-manual.sh も
// 同じファイルを読む。ファイルが無い・読めない場合はここで失敗させる
// （片方だけ版が上がる事故を防ぐため、既定値へのフォールバックはしない）。
val versionProps = Properties().apply {
    rootProject.file("../version.properties").inputStream().use { load(it) }
}
val appVersionCode = versionProps.getProperty("versionCode").toInt()
val appVersionName = versionProps.getProperty("versionName")

android {
    namespace = "mascot.overlay"
    // v3.9.85 (sub 3384): ライブ通知（昇格通知）API のため 36。
    // targetSdk は据え置き（変更は別判断）。
    compileSdk = 36

    defaultConfig {
        // applicationId は配布済み APK の上書き更新のため変えない（v4.0.9）。ソースのパッケージ名（namespace）とは別。
        applicationId = "jp.hiromu.myuchan.mascot"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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
}

dependencies {
    // 実行時はフレームワークAPIのみ。
    testImplementation("junit:junit:4.13.2")
    // Android provides org.json at runtime. Local JVM tests need an implementation.
    testImplementation("org.json:json:20240303")
}
