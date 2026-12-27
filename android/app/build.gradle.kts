import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val signing = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

android {
    namespace = "com.mediasafe.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.mediasafe.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.3.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signing.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            ndk.abiFilters += "x86_64"
            // Экраны без аккаунта, с поддельным Telegram внутри: gradlew assembleDebug -Pdemo
            buildConfigField("boolean", "DEMO", providers.gradleProperty("demo").isPresent.toString())
        }
        release {
            isMinifyEnabled = false
            ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("boolean", "DEMO", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        // Образцы шифрования общие с программой для Windows.
        getByName("test").resources.srcDir("../../vectors")
    }

    testOptions {
        unitTests.all { task ->
            task.maxParallelForks = 4
            task.systemProperty("vectors", file("../../vectors").path)
            // Образцы шифрования для программы под Windows: gradlew testDebugUnitTest -PwriteVectors=папка
            providers.gradleProperty("writeVectors").orNull?.let { task.systemProperty("writeVectors", it) }
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        resources.excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        // Сжатая библиотека Telegram делает файл установки вдвое меньше.
        jniLibs.useLegacyPackaging = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel)

    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.video)
    implementation(libs.camera.view)
    implementation(libs.exifinterface)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.work.runtime)
    implementation(libs.biometric)

    implementation(libs.tink)
    implementation(libs.bouncycastle)
    implementation(libs.zxing)

    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
