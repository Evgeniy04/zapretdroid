import java.io.ByteArrayOutputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ndkVer = "27.2.12479018"
val appVersionName = "1.0.0"
val appVersionCode = 1

/** ABI -> clang target triple (API level appended later). */
val byedpiAbis = mapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "armeabi-v7a" to "armv7a-linux-androideabi",
    "x86_64" to "x86_64-linux-android",
    "x86" to "i686-linux-android",
)
val byedpiApi = 26
val byedpiSrcDir = rootProject.file("third_party/byedpi")
val byedpiPatchedProxy = file("src/main/byedpi/proxy.c")
val byedpiOutDir = layout.buildDirectory.dir("generated/byedpi/jniLibs")

android {
    namespace = "io.github.evgeniy04.zapretdroid"
    compileSdk = 35
    ndkVersion = ndkVer

    defaultConfig {
        applicationId = "io.github.evgeniy04.zapretdroid"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }
        externalNativeBuild {
            ndkBuild {
                // Only the JNI library; skip hev's standalone executable.
                targets += listOf("hev-socks5-tunnel")
                cFlags += listOf("-DPKGNAME=io/github/evgeniy04/zapretdroid/vpn", "-DCLSNAME=TProxy")
            }
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    signingConfigs {
        create("release") {
            // CI writes keystore.properties when ANDROID_KEYSTORE_BASE64 & co. are set.
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                val p = Properties().apply { propsFile.inputStream().use { load(it) } }
                storeFile = rootProject.file(p.getProperty("storeFile"))
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            } else {
                // Fallback: debug keystore, so the APK is always installable.
                val debug = File(System.getProperty("user.home"), ".android/debug.keystore")
                storeFile = debug
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(byedpiOutDir)
        }
    }

    packaging {
        jniLibs {
            // byedpi runs as an executable from nativeLibraryDir; it must be extracted.
            useLegacyPackaging = true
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
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(project(":core"))
}

// ---------------------------------------------------------------------------
// byedpi (MIT, https://github.com/hufrea/byedpi) as a PIE executable per ABI,
// named libbyedpi.so so Android installs it into nativeLibraryDir.
// ---------------------------------------------------------------------------
val buildByedpi by tasks.registering {
    group = "build"
    description = "Cross-compiles byedpi for every ABI with the NDK clang."
    val sources = listOf("packets.c", "main.c", "conev.c", "proxy.c", "desync.c", "mpool.c", "extend.c")
    inputs.files(sources.map { File(byedpiSrcDir, it) })
    inputs.file(byedpiPatchedProxy)
    inputs.files(byedpiSrcDir.listFiles { f -> f.name.endsWith(".h") }?.toList() ?: emptyList<File>())
    outputs.dir(byedpiOutDir)
    doLast {
        val ndkDir = android.ndkDirectory
        val os = System.getProperty("os.name").lowercase()
        val hostTag = when {
            os.contains("mac") || os.contains("darwin") -> "darwin-x86_64"
            os.contains("win") -> "windows-x86_64"
            else -> "linux-x86_64"
        }
        val bin = File(ndkDir, "toolchains/llvm/prebuilt/$hostTag/bin")
        val clang = File(bin, if (hostTag.startsWith("windows")) "clang.exe" else "clang")
        check(clang.exists()) { "NDK clang not found at $clang" }
        val outRoot = byedpiOutDir.get().asFile
        for ((abi, triple) in byedpiAbis) {
            val outDir = File(outRoot, abi).apply { mkdirs() }
            val out = File(outDir, "libbyedpi.so")
            val cmd = mutableListOf(
                clang.absolutePath,
                "--target=$triple$byedpiApi",
                "-D_DEFAULT_SOURCE", "-I", byedpiSrcDir.absolutePath,
                "-std=c99", "-O2", "-Wall", "-Wno-unused", "-Wno-unused-parameter",
                "-fPIE", "-pie",
                "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
                "-s",
                "-o", out.absolutePath,
            )
            // proxy.c is our patched copy (DNS redirect to the in-app DoH resolver).
            cmd += sources.map { if (it == "proxy.c") byedpiPatchedProxy.absolutePath else File(byedpiSrcDir, it).absolutePath }
            val log = ByteArrayOutputStream()
            val result = project.exec {
                commandLine(cmd)
                standardOutput = log
                errorOutput = log
                isIgnoreExitValue = true
            }
            if (result.exitValue != 0) {
                throw GradleException("byedpi build failed for $abi:\n$log")
            }
        }
    }
}

tasks.named("preBuild") { dependsOn(buildByedpi) }

// Name APKs zapretdroid-<version>-universal.apk
android.applicationVariants.all {
    val variant = this
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
            "zapretdroid-${variant.versionName}-universal${if (variant.buildType.name == "debug") "-debug" else ""}.apk"
    }
}
