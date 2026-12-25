import java.util.Properties
import groovy.json.JsonOutput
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
val publishedCode = appVersion.getProperty("publishedVersionCode").toInt()
gradle.taskGraph.whenReady {
    if (allTasks.any { it.project.path == ":app" && it.name.contains("Release") }) {
        check(buildVersionCode > publishedCode && !providers.gradleProperty("submarineVersionCode").isPresent) {
            "Release requires a new committed versionCode above $publishedCode without overrides."
        }
    }
}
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
val bundledPushChannel = JsonSlurper().parseText(providers.fileContents(layout.projectDirectory.file(
    "config/standard-push-channel.json")).asText.get()) as Map<*, *>
val customPushRelay = providers.environmentVariable("SUBMARINE_STANDARD_RELAY").orNull?.takeIf { it.isNotBlank() }
val pairingOperator = if (groupBot) "" else providers.environmentVariable("SUBMARINE_PAIRING_OPERATOR").orNull
    ?: if (customPushRelay == null) bundledPushChannel["operatorProfile"] as String else ""
require(pairingOperator.isEmpty() || pairingOperator.matches(Regex("[a-f0-9]{64}")))
val firebaseClient = rootProject.file(".firebase/google-services.json")
val firebaseSettings = if (!groupBot && firebaseClient.isFile) {
    val config = JsonSlurper().parse(firebaseClient) as Map<*, *>
    val project = config["project_info"] as Map<*, *>
    val apps = (config["client"] as List<*>).mapNotNull { item ->
        val client = item as? Map<*, *> ?: return@mapNotNull null
        val info = client["client_info"] as? Map<*, *> ?: return@mapNotNull null
        val android = info["android_client_info"] as? Map<*, *> ?: return@mapNotNull null
        val name = android["package_name"] as? String ?: return@mapNotNull null
        val id = info["mobilesdk_app_id"] as? String ?: return@mapNotNull null
        val key = ((client["api_key"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("current_key") as? String
            ?: return@mapNotNull null
        name to mapOf("app" to id, "key" to key)
    }.toMap()
    JsonOutput.toJson(mapOf("project" to project["project_id"], "sender" to project["project_number"], "apps" to apps))
} else "{}"
val standardRelay = when {
    groupBot -> ""
    customPushRelay != null -> rootProject.file(customPushRelay).readText()
    else -> JsonOutput.toJson(bundledPushChannel["relay"] as Map<*, *>)
}
val groupInviteAssets = layout.buildDirectory.dir("generated/groupInviteAssets")
val bundleGroupInviteInstaller = tasks.register<Zip>("bundleGroupInviteInstaller") {
    destinationDirectory.set(groupInviteAssets)
    archiveFileName.set("submarine-invites.pyz")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(rootProject.file("submarine_push")) {
        include("group_join.py", "group_join_wsgi.py", "relay_protocol.py", "relay_transport.py", "requirements.txt")
    }
    from(rootProject.file("submarine_push/group_join_setup.py")) {
        rename { "__main__.py" }
    }
}
val groupInviteHostingAssets = layout.buildDirectory.dir("generated/groupInviteHostingAssets")
val copyGroupInviteHostingLoader = tasks.register<Sync>("copyGroupInviteHostingLoader") {
    from(rootProject.file("submarine_push/group_join_pythonanywhere.py"))
    into(groupInviteHostingAssets)
}
if (!groupBot) {
    tasks.configureEach {
        if (name == "preBuild") dependsOn(bundleGroupInviteInstaller,copyGroupInviteHostingLoader)
    }
}
if (hasReleaseSigning) {
    check(releaseSigning.values.all { !it.isNullOrBlank() }) { "Configure all four SUBMARINE_RELEASE_* signing variables." }
    check(rootProject.file(releaseSigning.getValue("SUBMARINE_RELEASE_KEYSTORE")!!).isFile) { "Release keystore file was not found." }
}
android {
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/yggdrasil/jniLibs"))
    namespace = "app.submarine"
    compileSdk = 35
    packaging.resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    if (groupBot) {
        sourceSets.getByName("main").manifest.srcFile("src/bot/AndroidManifest.xml")
        packaging.jniLibs.excludes += "**/libjingle_peerconnection_so.so"
        packaging.jniLibs.excludes += "**/libsubmarine_ygg.so"
    } else {
        sourceSets.getByName("main").assets.srcDir(groupInviteAssets)
        sourceSets.getByName("main").assets.srcDir(groupInviteHostingAssets)
    }
    defaultConfig {
        applicationId = if (groupBot) "app.submarine.bot" else "app.submarine"
        manifestPlaceholders["submarineAppLabel"] = if (groupBot) "Submarine Bot" else "Submarine 8+"
        manifestPlaceholders["submarineIcon"] = if (groupBot) "@mipmap/ic_launcher_bot" else "@mipmap/ic_launcher"
        manifestPlaceholders["submarineAltIcon"] = if (groupBot) "@mipmap/ic_launcher_bot" else "@mipmap/ic_launcher_pixel"
        buildConfigField("boolean", "GROUP_BOT", groupBot.toString())
        buildConfigField("String", "FIREBASE_CLIENT", JsonOutput.toJson(firebaseSettings))
        buildConfigField("String", "STANDARD_PUSH_RELAY", JsonOutput.toJson(standardRelay))
        buildConfigField("String", "PUSH_PAIRING_OPERATOR", JsonOutput.toJson(pairingOperator))
        minSdk = 26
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
    implementation("com.google.firebase:firebase-messaging:25.1.3")
    constraints {
        implementation("com.google.android.datatransport:transport-api:3.1.0")
        implementation("com.google.android.gms:play-services-basement:18.9.0")
    }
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
