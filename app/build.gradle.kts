import java.util.Properties

plugins {
    id("com.android.application") version "9.5.3"
}

// Release signing (see README): keystore path and alias from keystore.properties in the repo root (not in git);
// the password comes from the environment variable EEGREC_STORE_PASSWORD, so it is never written to a file.
val releaseSigning = rootProject.file("../keystore.properties").takeIf { it.exists() }
    ?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }

android {
    namespace = "org.eegrecorder"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.eegrecorder"
        minSdk = 30
        targetSdk = 34 // same as the remoter (eego remote): no Android 17 local-network prompt; specialUse FGS needs 34
        versionCode = 1
        versionName = "0.1.0"
    }
    signingConfigs {
        if (releaseSigning != null) create("release") {
            storeFile = file(releaseSigning.getProperty("storeFile"))
            keyAlias = releaseSigning.getProperty("keyAlias")
            storePassword = System.getenv("EEGREC_STORE_PASSWORD")
            keyPassword = System.getenv("EEGREC_STORE_PASSWORD") // PKCS12 keystore: one password for both
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true // android.util.Log etc. do nothing in plain-JVM tests
        unitTests.all { t -> System.getProperty("preview.log")?.let { t.systemProperty("preview.log", it) } }
    }
    packaging {
        resources { excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties") }
    }
}

dependencies {
    // Few dependencies on purpose (see CLAUDE.md): gRPC over OkHttp, no generated code yet.
    implementation("io.grpc:grpc-okhttp:1.86.0")
    implementation("io.grpc:grpc-stub:1.86.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814") // real org.json for plain-JVM tests
}
