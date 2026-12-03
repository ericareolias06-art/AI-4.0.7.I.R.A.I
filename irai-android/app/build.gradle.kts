plugins {
    id("com.android.application")
}

val uploadStoreFile = providers.gradleProperty("IRAI_UPLOAD_STORE_FILE").orNull
val uploadStorePassword = providers.gradleProperty("IRAI_UPLOAD_STORE_PASSWORD").orNull
val uploadKeyAlias = providers.gradleProperty("IRAI_UPLOAD_KEY_ALIAS").orNull
val uploadKeyPassword = providers.gradleProperty("IRAI_UPLOAD_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    uploadStoreFile,
    uploadStorePassword,
    uploadKeyAlias,
    uploadKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "com.iraitec"
    compileSdk = 36
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    defaultConfig {
        applicationId = "com.Iraitec"
        minSdk = 24
        targetSdk = 36
        versionCode = 18 // Verify availability in Play Console before upload
        versionName = "1.6.10"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(uploadStoreFile!!)
                storePassword = uploadStorePassword!!
                keyAlias = uploadKeyAlias!!
                keyPassword = uploadKeyPassword!!
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}
dependencies {
    implementation("org.maplibre.gl:android-sdk:11.8.0")
    implementation("com.android.billingclient:billing-ktx:8.0.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.16.1")
    // LiteRT-LM 0.16.1 calls SendChannel.close$default on the interface itself.
    // Coroutines 1.9.0 lacks this ABI; see LiteRT-LM issue #2812.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
}

