plugins {
    alias(libs.plugins.android.application)
}

val serverBaseUrl: String = providers.gradleProperty("campus.serverBaseUrl")
    .getOrElse("http://10.0.2.2:5000/api/v1")
val webStartUrl: String = providers.gradleProperty("campus.webStartUrl")
    .getOrElse("http://appassets.androidplatform.net/assets/home.html")

android {
    namespace = "com.example.blescanner"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.example.blescanner"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 서버/웹 주소를 정하는 유일한 곳 (변경: -Pcampus.serverBaseUrl=...).
        buildConfigField("String", "SERVER_BASE_URL", "\"$serverBaseUrl\"")
        buildConfigField("String", "WEB_START_URL", "\"$webStartUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    sourceSets {
        // WebView 게임은 저장소 최상위 web/ 폴더에 있고 앱 assets 로 포함된다.
        getByName("main").assets.srcDir("../web")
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
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.play.services.location)

    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.retrofit2:converter-scalars:2.9.0")
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.webkit)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}