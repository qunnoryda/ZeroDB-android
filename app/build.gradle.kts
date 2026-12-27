import java.net.URI
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.google.devtools.ksp")
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

abstract class PrepareExtractor : DefaultTask() {
    @get:OutputDirectory abstract val resourcesDir: DirectoryProperty
    @TaskAction fun download() {
        val ytVersion = "2026.12.12"
        val ytHash = "64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf"
        val file = resourcesDir.file("raw/ytdlp").get().asFile
        file.parentFile.mkdirs()
        val url = URI("https://github.com/yt-dlp/yt-dlp/releases/download/$ytVersion/yt-dlp").toURL()
        val bytes = url.openConnection().apply {
            connectTimeout = 15000
            readTimeout = 30000
        }.getInputStream().use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(digest == ytHash) { "yt-dlp SHA-256 mismatch" }
        file.writeBytes(bytes)
    }
}
val prepareExtractor = tasks.register<PrepareExtractor>("prepareExtractor")
val arm64Only = providers.gradleProperty("zerodbArm64").map(String::toBooleanStrict).orElse(false)
androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(prepareExtractor, PrepareExtractor::resourcesDir)
    // The file tells the version and when it was built. Windows allows no colon in a name.
    val builtAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm"))
    if (variant.buildType == "release") variant.outputs.forEach {
        it.outputFileName.set(it.versionName.map { version -> "ZeroDB-$version-$builtAt.apk" })
    }
}

android {
    namespace = "app.zerodb.player"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "app.zerodb.player"
        minSdk = 26
        targetSdk = 37
        versionCode = 15
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (arm64Only.get()) ndk.abiFilters.add("arm64-v8a")
    }
    buildFeatures { compose = true }
    compileOptions { isCoreLibraryDesugaringEnabled = true }
    packaging.jniLibs.useLegacyPackaging = true
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.browser:browser:1.10.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.snakeyaml:snakeyaml-engine:3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
