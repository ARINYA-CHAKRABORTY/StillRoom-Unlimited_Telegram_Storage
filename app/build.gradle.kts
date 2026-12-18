import java.util.Properties
import java.security.MessageDigest
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

val telegram = Properties().apply {
    rootProject.file("telegram.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
val apiId = (providers.environmentVariable("TELEGRAM_API_ID").orNull
    ?: telegram.getProperty("apiId")).orEmpty().toIntOrNull() ?: 0
val apiHash = (providers.environmentVariable("TELEGRAM_API_HASH").orNull
    ?: telegram.getProperty("apiHash")).orEmpty()
require(apiHash.isEmpty() || apiHash.matches(Regex("[0-9a-fA-F]{32}"))) { "Invalid Telegram API hash" }

tasks.configureEach {
    if (name == "preReleaseBuild") doFirst {
        check(apiId > 0 && apiHash.isNotEmpty()) {
            "Set TELEGRAM_API_ID and TELEGRAM_API_HASH before building a public release."
        }
    }
}

val tdlibAar = providers.provider {
    configurations.getByName("debugRuntimeClasspath").incoming.artifactView {
        componentFilter { id ->
            id is ModuleComponentIdentifier && id.group == "io.github.tdlib-android" && id.module == "core"
        }
    }.files
}
val verifyTdlibAar by tasks.registering {
    inputs.files(tdlibAar)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        tdlibAar.get().singleFile.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        check(sha256 == "1ec6d6c6c83b655349d8a91182145cdd5400392246136ad79432253ad6004106") {
            "The TDLib Android AAR does not match the verified checksum."
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyTdlibAar) }

android {
    namespace = "com.pocketalbums.backup"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.pocketalbums.backup"
        minSdk = 30
        targetSdk = 35
        versionCode = 65
        versionName = "0.8.45"
        buildConfigField("int", "TELEGRAM_API_ID", apiId.toString())
        buildConfigField("String", "TELEGRAM_API_HASH", "\"$apiHash\"")
    }
    // Same signer as the existing development installs. Never use this signer for Play.
    buildTypes {
        create("friends") {
            initWith(getByName("release"))
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
kapt { arguments { arg("room.schemaLocation", file("schemas").path) } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    implementation("androidx.room:room-paging:2.7.1")
    kapt("androidx.room:room-compiler:2.7.1")
    implementation("androidx.paging:paging-compose:3.3.6")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("io.coil-kt.coil3:coil-compose:3.2.0")
    implementation("io.github.tdlib-android:core:0.1.1")
    testImplementation("junit:junit:4.13.2")
}
