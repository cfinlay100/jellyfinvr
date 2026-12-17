import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

plugins {
    id("com.android.application") version "8.11.1"
    id("org.jetbrains.kotlin.android") version "2.2.0"
    id("com.meta.spatial.plugin") version "0.15.0"
}

// Explicit opt-in while the replacement runtime is undergoing device testing.
val sourcePlayer = providers.gradleProperty("sourcePlayer").map(String::toBooleanStrict).orElse(false).get()
val playerDir = rootProject.file("build/native/out")

// The release key lives outside the repository. Without it, release builds stay unsigned.
val signingPath = providers.gradleProperty("releaseSigning")
val signingFile = File(signingPath.orNull ?: (System.getProperty("user.home") + "/.config/finema/signing.properties"))
check(signingFile.isFile || !signingPath.isPresent) { "No signing properties at $signingFile" }
val signing = Properties().apply { if (signingFile.isFile) signingFile.inputStream().use(::load) }
fun signingValue(key: String) = signing.getProperty(key) ?: error("$key missing from $signingFile")

android {
    signingConfigs {
        if (!signing.isEmpty) create("release") {
            storeFile = File(signingValue("storeFile"))
            storePassword = signingValue("storePassword")
            keyAlias = signingValue("keyAlias")
            keyPassword = signingValue("keyPassword")
            // Meta asks Quest builds for both v1 and v2 signatures.
            enableV1Signing = true
            enableV2Signing = true
        }
    }
    buildTypes {
        getByName("release") { signingConfig = signingConfigs.findByName("release") }
    }
    if (sourcePlayer) {
        check(playerDir.resolve("jniLibs/arm64-v8a/libplayer.so").isFile) {
            "Build the arm64 player with scripts/native/build.sh first"
        }
        sourceSets.getByName("main") {
            java.srcDir(playerDir.resolve("java"))
            jniLibs.srcDir(playerDir.resolve("jniLibs"))
            assets.srcDir(playerDir.resolve("assets"))
        }
    }
    buildFeatures { buildConfig = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2") }
    }
    namespace = "dev.jellyfinvr"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.jellyfinvr"
        testInstrumentationRunner = "dev.jellyfinvr.QuestChecks"
        minSdk = 34
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0-rc1"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.meta.spatial:meta-spatial-sdk-isdk:0.15.0")
    if (!sourcePlayer) implementation("io.github.abdallahmehiz:mpv-android-lib:0.1.12")
    implementation("com.meta.spatial:meta-spatial-sdk:0.15.0")
    implementation("com.meta.spatial:meta-spatial-sdk-vr:0.15.0")
    implementation("com.meta.spatial:meta-spatial-sdk-toolkit:0.15.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20250517")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("junit:junit:4.13.2")
}

// Match the native inventory to the exact inputs used by this build.
tasks.register("releaseInventory") {
    val artifacts = configurations.getByName("releaseRuntimeClasspath").incoming.artifacts
    inputs.files(artifacts.artifactFiles)
    val report = layout.buildDirectory.file("reports/release-dependencies.tsv")
    outputs.file(report)
    doLast {
        val lines = artifacts.artifacts.map { item ->
            val digest = MessageDigest.getInstance("SHA-256")
            item.file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val hash = HexFormat.of().formatHex(digest.digest())
            "${item.id.componentIdentifier.displayName}\t${item.file.name}\t$hash"
        }.sorted()
        report.get().asFile.apply {
            parentFile.mkdirs()
            writeText("component\tfile\tsha256\n" + lines.joinToString("\n", postfix = "\n"))
        }
    }
}
