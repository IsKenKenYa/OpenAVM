import java.util.Properties

plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

fun resolveAndroidJar(): File {
    val props = Properties()
    val localProps = rootProject.file("local.properties")
    if (localProps.exists()) {
        localProps.inputStream().use { props.load(it) }
    }
    val sdkDir = props.getProperty("sdk.dir")
        ?: System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("未配置 sdk.dir 或 ANDROID_HOME，无法定位 android.jar")
    val candidates = listOf(
        File(sdkDir, "platforms/android-37.2/android.jar"),
        File(sdkDir, "platforms/android-37.0/android.jar"),
        File(sdkDir, "platforms/android-37/android.jar"),
        File(sdkDir, "platforms/android-36/android.jar"),
    )
    return candidates.firstOrNull { it.exists() }
        ?: error("缺少 android-37/36 SDK 平台包，请检查 $sdkDir/platforms")
}

dependencies {
    compileOnly(files(resolveAndroidJar()))
}
