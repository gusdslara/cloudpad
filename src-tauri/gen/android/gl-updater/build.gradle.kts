// gl-updater: atualização automática e avisos (push por polling) a partir de apps.gustavolara.pro.
// Módulo vendorizado: a cópia oficial fica em apps-hub/android/gl-updater; sincronize com apps-hub/tools/sync-android.sh.
// Só Java + APIs do framework (sem AndroidX), então serve para apps Compose, Views, NativeActivity, Tauri e Wear OS.
plugins {
    id("com.android.library")
}

android {
    namespace = "pro.gustavolara.apps"
    compileSdk = 34 // código usa APIs até 34; 34 funciona do AGP 8.1 ao 9.x
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
