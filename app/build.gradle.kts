import java.util.Properties
import java.net.URI
import groovy.json.JsonSlurper
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}
val appVersion = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
val buildVersionCode = providers.gradleProperty("submarineVersionCode").orElse(appVersion.getProperty("versionCode")).get().toInt()
val buildVersionSeries = appVersion.getProperty("versionSeries", "0.1")
val version02Base = appVersion.getProperty("version02Base", "407").toInt()
val buildVersionOffset = when (buildVersionSeries) {
    "0.1" -> 0
    "0.2" -> version02Base
    "0.3" -> version02Base + 1000
    else -> error("Unsupported Submarine version series.")
}
check(buildVersionCode >= buildVersionOffset + if (buildVersionSeries == "0.3") 0 else 1)
val releaseSigning = listOf(
    "SUBMARINE_RELEASE_KEYSTORE",
    "SUBMARINE_RELEASE_STORE_PASSWORD",
    "SUBMARINE_RELEASE_KEY_ALIAS",
    "SUBMARINE_RELEASE_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it).orNull }
val hasReleaseSigning = releaseSigning.values.any { it != null }
val releaseAppearanceWord = providers.environmentVariable("SUBMARINE_RELEASE_APPEARANCE_WORD")
    .orElse(providers.fileContents(rootProject.layout.projectDirectory.file(".env.release-appearance")).asText.map { it.trim() })
    .orElse("World")
    .get()
require(releaseAppearanceWord.matches(Regex("[A-Za-z0-9]{1,64}"))) {
    "The appearance unlock word must use 1–64 ASCII letters or digits."
}
val sideBySideDebug = providers.gradleProperty("sideBySideDebug").orElse("false").get().toBoolean()
val groupBot = providers.gradleProperty("submarineGroupBot").orElse("false").get().toBoolean()
val firebaseConfig = if(groupBot) null else providers.fileContents(
    rootProject.layout.projectDirectory.file(".firebase/google-services.json")
).asText.orNull
val firebaseValues = firebaseConfig?.let { json ->
    val config=JsonSlurper().parseText(json) as Map<*,*>
    val project=config["project_info"] as Map<*,*>
    val packageName=if(sideBySideDebug) "app.submarine.debug" else "app.submarine"
    val client=(config["client"] as List<*>).filterIsInstance<Map<*,*>>().firstOrNull {
        val info=it["client_info"] as? Map<*,*>
        (info?.get("android_client_info") as? Map<*,*>)?.get("package_name")==packageName
    } ?: error("The Firebase configuration needs an Android client for $packageName.")
    val info=client["client_info"] as Map<*,*>
    val apiKeys=(client["api_key"] as? List<*>)?.filterIsInstance<Map<*,*>>().orEmpty()
    mapOf("FIREBASE_APP_ID" to info["mobilesdk_app_id"],
        "FIREBASE_API_KEY" to apiKeys.firstNotNullOfOrNull { it["current_key"] as? String },
        "FIREBASE_PROJECT_ID" to project["project_id"],
        "FIREBASE_SENDER_ID" to project["project_number"]).mapValues { (_,value) -> value?.toString().orEmpty() }
} ?: emptyMap()
val pushValues = listOf("PUSH_RELAY", "FIREBASE_APP_ID", "FIREBASE_API_KEY", "FIREBASE_PROJECT_ID", "FIREBASE_SENDER_ID")
    .associateWith { key -> providers.environmentVariable("SUBMARINE_$key").orElse(firebaseValues[key].orEmpty()).get().trim() }
val pushEnabled = !groupBot && pushValues.filterKeys { it != "PUSH_RELAY" }.values.all { it.isNotEmpty() }
if(!groupBot && (firebaseConfig!=null || pushValues.values.any { it.isNotEmpty() })) {
    require(pushEnabled && pushValues.values.filter { it.isNotEmpty() }.all { it.matches(Regex("[A-Za-z0-9_:/.-]{1,250}")) })
    pushValues.getValue("PUSH_RELAY").takeIf { it.isNotEmpty() }?.let {
        val relay = URI(it)
        require(relay.scheme == "https" && relay.host != null && relay.rawUserInfo == null)
    }
}
if (hasReleaseSigning) {
    check(releaseSigning.values.all { !it.isNullOrBlank() }) { "Configure all four SUBMARINE_RELEASE_* signing variables." }
    check(rootProject.file(releaseSigning.getValue("SUBMARINE_RELEASE_KEYSTORE")!!).isFile) { "Release keystore file was not found." }
}
android {
    namespace = "app.submarine"
    compileSdk = 35
    packaging.resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    if (groupBot) {
        sourceSets.getByName("main").manifest.srcFile("src/bot/AndroidManifest.xml")
        packaging.jniLibs.excludes += "**/libjingle_peerconnection_so.so"
    }
    sourceSets.getByName("main").java.srcDir(if(pushEnabled) "src/push/java" else "src/noPush/java")
    if(pushEnabled) {
        sourceSets.getByName("debug").manifest.srcFile("src/push/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/push/AndroidManifest.xml")
    }
    defaultConfig {
        applicationId = if (groupBot) "app.submarine.bot" else "app.submarine"
        manifestPlaceholders["submarineAppLabel"] = if (groupBot) "Submarine Bot" else "Submarine"
        manifestPlaceholders["submarineIcon"] = if (groupBot) "@mipmap/ic_launcher_bot" else "@mipmap/ic_launcher"
        manifestPlaceholders["submarineAltIcon"] = if (groupBot) "@mipmap/ic_launcher_bot" else "@mipmap/ic_launcher_pixel"
        buildConfigField("boolean", "GROUP_BOT", groupBot.toString())
        buildConfigField("boolean", "PUSH_CONFIGURED", pushEnabled.toString())
        pushValues.forEach { (key,value) -> buildConfigField("String",key,"\"${if(pushEnabled) value else ""}\"") }
        minSdk = 29
        targetSdk = 35
        versionCode = buildVersionCode
        versionName = "$buildVersionSeries.${buildVersionCode - buildVersionOffset}"
        buildConfigField("int", "VERSION_0_2_BASE", version02Base.toString())
        buildConfigField("String", "APPEARANCE_UNLOCK_WORD", "\"World\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("androidTest").assets.srcDir("src/test/resources")
    if (hasReleaseSigning) {
        signingConfigs.create("externalRelease") {
            storeFile = rootProject.file(releaseSigning.getValue("SUBMARINE_RELEASE_KEYSTORE")!!)
            storePassword = releaseSigning.getValue("SUBMARINE_RELEASE_STORE_PASSWORD")
            keyAlias = releaseSigning.getValue("SUBMARINE_RELEASE_KEY_ALIAS")
            keyPassword = releaseSigning.getValue("SUBMARINE_RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        debug {
            if (sideBySideDebug) {
                applicationIdSuffix = ".debug"
                versionNameSuffix = "-debug"
            }
        }
        release {
            buildConfigField("String", "APPEARANCE_UNLOCK_WORD", "\"$releaseAppearanceWord\"")
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("externalRelease")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),"proguard-rules.pro")
        }
    }
    lint { abortOnError = true }
}
tasks.configureEach {
    if (name == "packageRelease" || name == "packageReleaseBundle" || name == "signReleaseBundle") {
        doFirst {
            check(hasReleaseSigning) { "Configure SUBMARINE_RELEASE_* before packaging a release." }
        }
    }
}
dependencies {
    if(pushEnabled) implementation("com.google.firebase:firebase-messaging:25.1.3")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("io.github.webrtc-sdk:android:150.7871.01")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
