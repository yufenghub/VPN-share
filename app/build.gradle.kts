import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")

    id("org.jetbrains.kotlin.plugin.compose")
}

fun sourceFingerprint(projectDir: File): Int {
    val roots = listOf(
        File(projectDir, "src/main/java") to setOf("kt", "java"),
        File(projectDir.parentFile, "datapath") to setOf("go"),
    )
    return roots.flatMap { (root, extensions) ->
        if (!root.isDirectory) emptyList()
        else root.walkTopDown()
            .filter { it.isFile && it.extension in extensions }
            .map { file -> file.relativeTo(projectDir.parentFile).invariantSeparatorsPath to file }
            .toList()
    }
        .sortedBy { it.first }
        .fold(7) { hash, (path, file) ->
            val normalized = file.readText().replace("\r\n", "\n")
            (hash * 31 + path.hashCode()) * 31 + normalized.hashCode()
        }
}

val gomobileBind by tasks.registering(Exec::class) {
    val goModule = rootProject.layout.projectDirectory.dir("datapath")
    val outputAar = layout.buildDirectory.file("gomobile/datapath.aar")

    inputs.dir(goModule).withPropertyName("goSources")
    outputs.file(outputAar).withPropertyName("aar")

    val goBin = File(System.getenv("GOBIN") ?: File(System.getProperty("user.home"), "go/bin").path)
    val executable = if (System.getProperty("os.name").startsWith("Windows")) "gomobile.exe" else "gomobile"
    val ndk = android.ndkDirectory

    workingDir = goModule.asFile
    environment("PATH", "${goBin.absolutePath}${File.pathSeparator}${System.getenv("PATH")}")
    environment("ANDROID_NDK_HOME", ndk.absolutePath)
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)

    doFirst {
        val gomobile = File(goBin, executable)
        check(gomobile.exists()) {
            "gomobile not found at ${gomobile.absolutePath} — " +
                "run: go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init"
        }
        outputAar.get().asFile.parentFile.mkdirs()
    }

    commandLine(
        File(goBin, executable).absolutePath,
        "bind",
        "-target=android/arm64,android/amd64",
        "-androidapi", "24",
        "-o", outputAar.get().asFile.absolutePath,
        ".",
    )
}

android {
    namespace = "dev.shizzi"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.vpnshare.hotspot"

        minSdk = 30
        targetSdk = 35
        versionCode = 13
        versionName = "1.2.10-adb"
        testInstrumentationRunner = "dev.shizzi.AdbRuntimeInstrumentation"

        buildConfigField("int", "SERVICE_BUILD_ID", "${sourceFingerprint(projectDir)}")

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    val keystoreProperties = Properties().apply {
        val file = rootProject.file("keystore.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file(".build-cache/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val path = keystoreProperties.getProperty("storeFile")
            if (path != null) {
                storeFile = rootProject.file(path)
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }

        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )

            if (keystoreProperties.getProperty("storeFile") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        textReport = true
        textOutput = file("stdout")
        htmlReport = false
        xmlReport = false
    }
}

tasks.named("preBuild") { dependsOn(gomobileBind) }

dependencies {

    implementation(files(layout.buildDirectory.file("gomobile/datapath.aar")))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.datastore:datastore-preferences:1.1.1")

    val composeBom = platform("androidx.compose:compose-bom:2025.11.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.materialkolor:material-color-utilities:2.1.1")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(project(":adb"))
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")

    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")

    testImplementation("junit:junit:4.13.2")

    testImplementation("org.json:json:20250107")
}
