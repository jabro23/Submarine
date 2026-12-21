plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseKey = providers.environmentVariable("SUBMARINE_RELEASE_KEYSTORE")
android {
    namespace = "app.submarine.firebaseadmin"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.submarine.firebaseadmin"
        minSdk = 29
        targetSdk = 35
        versionCode = 17
        versionName = "1.16"
    }
    if (releaseKey.isPresent) {
        signingConfigs.create("externalRelease") {
            storeFile = rootProject.file(releaseKey.get())
            storePassword = providers.environmentVariable("SUBMARINE_RELEASE_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("SUBMARINE_RELEASE_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("SUBMARINE_RELEASE_KEY_PASSWORD").get()
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("externalRelease")
    }
    buildTypes.getByName("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),"proguard-rules.pro")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging.resources.excludes += "META-INF/versions/**/OSGI-INF/MANIFEST.MF"
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("com.github.mwiede:jsch:2.28.7")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation("junit:junit:4.13.2")
}
