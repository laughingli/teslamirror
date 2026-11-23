plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreFile = file("src/main/res/raw/keystore.p12")
val leKeystoreFile = file("../scripts/certs/keystore.p12")
val keystorePass = "teslacast"

tasks.register("generateKeystore") {
    doLast {
        val javaHome = File(System.getProperty("java.home"))
        val keytoolExe = if (org.apache.tools.ant.taskdefs.condition.Os.isFamily("windows"))
            File(javaHome, "bin/keytool.exe").absolutePath
        else
            File(javaHome, "bin/keytool").absolutePath
        if (leKeystoreFile.exists()) {
            keystoreFile.parentFile.mkdirs()
            leKeystoreFile.copyTo(keystoreFile, overwrite = true)
            logger.lifecycle("Using Let's Encrypt keystore from scripts/certs/: ${leKeystoreFile.absolutePath}")
            return@doLast
        }
        if (keystoreFile.exists()) {
            logger.lifecycle("Keystore already exists: ${keystoreFile.absolutePath}")
            return@doLast
        }
        keystoreFile.parentFile.mkdirs()
        val cmd = listOf(
            keytoolExe,
            "-J-Dkeystore.pkcs12.legacy=true",
            "-genkeypair",
            "-alias", "teslacast",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "3650",
            "-dname", "CN=TeslaCast, OU=TeslaCast, O=TeslaCast, C=CN",
            "-ext", "san=ip:127.0.0.1,ip:192.168.43.1,ip:192.168.137.1,ip:100.99.9.9,dns:localhost,dns:carplay.tesair.co,dns:laughinglee.duckdns.org",
            "-keypass", keystorePass,
            "-storepass", keystorePass,
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath
        )
        logger.lifecycle("Running: ${cmd.joinToString(" ")}")
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        if (exit != 0) {
            throw GradleException("keytool failed (exit=$exit):\n$out")
        }
        logger.lifecycle("Keystore generated (self-signed fallback): ${keystoreFile.absolutePath}")
    }
}

tasks.whenTaskAdded {
    if (name == "preBuild" || name == "mergeDebugResources" || name == "mergeReleaseResources") {
        dependsOn("generateKeystore")
    }
}

android {
    namespace = "com.teslacast.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.teslacast.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 34
        versionName = "1.34.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        aidl = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("io.github.webrtc-sdk:android:125.6422.06")
}
