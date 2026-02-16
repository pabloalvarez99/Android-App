plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace   = "com.now.app"
    compileSdk  = 35

    defaultConfig {
        applicationId = "com.now.app"
        minSdk        = 26    // Android 8.0 — cubre >92% de dispositivos activos
        targetSdk     = 35
        versionCode   = 1
        versionName   = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose     = true
        buildConfig = true   // Necesario para BuildConfig.BASE_URL y WS_BASE_URL
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    buildTypes {
        release {
            isMinifyEnabled   = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")

            // ⚠️ Reemplazar <subdomain> con el subdominio real de tu Worker
            buildConfigField("String", "BASE_URL",    "\"https://now-api.<subdomain>.workers.dev\"")
            buildConfigField("String", "WS_BASE_URL", "\"wss://now-api.<subdomain>.workers.dev\"")
        }
        debug {
            // Usar la misma URL de producción en debug (wrangler deploy expone URL pública)
            buildConfigField("String", "BASE_URL",    "\"https://now-api.<subdomain>.workers.dev\"")
            buildConfigField("String", "WS_BASE_URL", "\"wss://now-api.<subdomain>.workers.dev\"")

            // Para desarrollo local con wrangler dev desde dispositivo físico:
            // 1. Obtener IP local: ipconfig (Windows) / ifconfig (Linux/Mac)
            // 2. Descomentar las dos líneas siguientes y comentar las de arriba:
            // buildConfigField("String", "BASE_URL",    "\"http://192.168.1.X:8787\"")
            // buildConfigField("String", "WS_BASE_URL", "\"ws://192.168.1.X:8787\"")
            // 3. Añadir android:usesCleartextTraffic="true" en el <application> del debug manifest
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
    // Compose BOM — gestiona versiones de todas las librerías Compose
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Lifecycle
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.runtime)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Networking
    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Security
    implementation(libs.androidx.security.crypto)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Tests
    testImplementation(libs.junit)
    testImplementation(libs.truth)
}
