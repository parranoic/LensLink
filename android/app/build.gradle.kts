plugins { id("com.android.application") version "9.3.1" }

android {
    namespace = "org.lenslink.camera"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.lenslink.camera"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "2.0.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    signingConfigs {
        val path = providers.environmentVariable("LENSLINK_KEYSTORE")
        if (path.isPresent) create("distribution") {
            storeFile = file(path.get())
            storePassword = providers.environmentVariable("LENSLINK_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("LENSLINK_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("LENSLINK_KEY_PASSWORD").get()
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("distribution") }
        create("diagnostics") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".diagnostics"
            versionNameSuffix = "-diagnostics"
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.window:window:1.4.0")
    implementation("androidx.window:window-java:1.4.0")
}
