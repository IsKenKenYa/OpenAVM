plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Fixed-address AppOS loader requires execve of an installed native file.
// Only an explicit debug build may include these experimental executables.
val appOsBuild = providers.gradleProperty("openavmAppOs").orNull?.let { id ->
    require(Regex("runtime\\.[A-Za-z0-9]{8}").matches(id))
    rootProject.file("../target/appos/$id/package").also { dir ->
        for (part in listOf("exec", "loader", "kernel", "unpack")) {
            require(dir.resolve("jniLibs/arm64-v8a/libappos$part.so").isFile) { "Incomplete AppOS build" }
        }
        for (notice in listOf("LICENSE", "NOTICE", "THIRD_PARTY_LICENSES.txt",
            "starnix/Fuchsia-BSD-2-Clause.txt", "cuttlefish-sepolicy-17174557.txt", "ubpf-Apache-2.0.txt")) {
            val file = dir.resolve("assets/appos/$notice")
            require(file.isFile && file.length() > 0) { "Missing native runtime notice: $notice" }
        }
    }
}

val gfxProbe = providers.gradleProperty("openavmGfxProbe").orNull == "true"
require(!gfxProbe || appOsBuild != null) { "The graphics probe needs the debug AppOS runtime" }
val gfxAsg = providers.gradleProperty("openavmGfxAsg").orNull ?: "auto"
require(gfxAsg in setOf("auto", "true", "false")) { "openavmGfxAsg accepts auto, true or false" }
require(gfxAsg != "true" || gfxProbe) { "ASG needs the debug graphics runtime" }

android {
    namespace = "org.openavm"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "org.openavm"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-alpha"
        buildConfigField("boolean", "APPOS_RUNTIME", "false")
        buildConfigField("boolean", "GFX_DESKTOP", "false")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs.getByName("debug") {
        enableV3Signing = true
    }

    buildTypes {
        debug {
            if (appOsBuild != null) buildConfigField("boolean", "APPOS_RUNTIME", "true")
            if (gfxProbe) buildConfigField("boolean", "GFX_DESKTOP", "true")
            buildConfigField("String", "GFX_ASG", "\"$gfxAsg\"")
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    appOsBuild?.let { appos ->
        sourceSets.getByName("debug").apply {
            jniLibs.directories.add(appos.resolve("jniLibs").absolutePath)
            assets.directories.add(appos.resolve("assets").absolutePath)
            if (gfxProbe) {
                val probe = rootProject.file("../target/appos/gfx-probe")
                for (file in listOf("jniLibs/arm64-v8a/libgfxstream_backend.so",
                    "jniLibs/arm64-v8a/libapposgfx.so", "jniLibs/arm64-v8a/libopenavm_gfx_smoke.so",
                    "assets/openavm-licenses/appos-graphics-bom.tsv", "assets/openavm-licenses/appos-graphics.txt")) {
                    require(probe.resolve(file).let { it.isFile && it.length() > 0 }) { "Missing graphics probe file: $file" }
                }
                jniLibs.directories.add(probe.resolve("jniLibs").absolutePath)
                assets.directories.add(probe.resolve("assets").absolutePath)
            }
        }
    }

    packaging {
        jniLibs {
            // 16 KiB 页设备要求未压缩按页边界直接映射加载
            useLegacyPackaging = false
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        // build-perf-probe.sh already strips this PIE. The host and Guest benchmarks
        // must run identical bytes, even when AGP uses a different NDK to strip JNI.
        variant.packaging.jniLibs.keepDebugSymbols.add("**/libopenavm_perf_probe.so")
        if (appOsBuild != null) {
            variant.packaging.jniLibs.useLegacyPackaging.set(true)
            variant.packaging.jniLibs.keepDebugSymbols.add("**/libappos*.so")
            if (gfxProbe) {
                variant.packaging.jniLibs.keepDebugSymbols.add("**/libgfxstream_backend.so")
                variant.packaging.jniLibs.keepDebugSymbols.add("**/libopenavm_gfx_smoke.so")
            }
        }
    }
}

dependencies {
    compileOnly(project(":avf-stubs"))

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.activity:activity-compose:1.13.1")

    // Compose BOM 2026.12.00 + Material 3 Expressive 1.5.0 (MD3E)
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.protobuf:protobuf-java:3.25.5")
    implementation("org.tukaani:xz:1.13")
    implementation("org.apache.commons:commons-compress:1.27.1") {
        // Only the bzip2 streams are used. Their sole external dependency is Commons IO.
        isTransitive = false
    }
    implementation("commons-io:commons-io:2.16.1")

    testImplementation(project(":avf-stubs"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
