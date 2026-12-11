import java.io.ByteArrayOutputStream
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/** Runs the NDK compiler. (Project.exec is gone in Gradle 9: the service that replaces it has to be injected.) */
interface ExecTool { @get:Inject val ops: ExecOperations }
val execTool: ExecTool = objects.newInstance(ExecTool::class.java)

val ndkVer = "27.2.12479018"
val appVersionName = "1.5.0"
val appVersionCode = 8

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
val byedpiPatchDir = layout.buildDirectory.dir("generated/byedpi/src")

// Small source edits applied to the submodule at build time (see UPDATING.md). Each "from"
// string must occur exactly once, otherwise the build fails instead of silently skipping a fix.
val byedpiEdits: Map<String, List<Pair<String, String>>> = mapOf(
    // --connect-to makes byedpi wait for the client's first bytes on *every* connection before
    // dialing out, which hangs protocols where the server speaks first (SMTP, IMAP, POP3, FTP).
    // Our only --connect-to group is selected by address, so the delay is not needed.
    "main.c" to listOf(
        "params.delay_conn = 1;" to "/* zapretdroid: no delayed connect */",
    ),
    // --pf compares ports in network byte order, so a range matches unrelated ports on
    // little-endian CPUs (i.e. every Android device).
    "extend.c" to listOf(
        "(dst->in.sin_port < dp->pf[0] || dst->in.sin_port > dp->pf[1])" to
            "(ntohs(dst->in.sin_port) < ntohs(dp->pf[0]) || ntohs(dst->in.sin_port) > ntohs(dp->pf[1]))",
        // Once the --tcp-timeout was lifted for a connection (the server has answered), do not arm
        // it again on the client's next send. Without this, protocols where the server speaks
        // first (SMTP, IMAP, FTP, SSH) keep the short timeout for their whole lifetime.
        "set_timeout(client->pair->fd, params.timeout)" to
            "client->pair->to_count >= 0 && set_timeout(client->pair->fd, params.timeout)",
        // --tls-timeout is global: it would watch every TLS connection, also in groups that have
        // nothing to fall back to (excluded hosts, the default group, Telegram ranges, the last
        // strategy of a chain), where the only thing a trigger can do is reset the connection
        // and, for the last strategy, make byedpi forget what it learned about the address.
        // Watch only where a trigger has somewhere to go: a group directly followed by a group
        // that takes over on a timeout or a reset.
        "client->mark = is_tls_chello(buffer, n);" to
            "client->mark = is_tls_chello(buffer, n) && dp->next && (dp->next->detect & DETECT_TORST);",
        // When the server's bytes are not TLS records the watch ends, but upstream leaves the
        // timer armed: it would go on firing for the life of the connection and reset it later.
        "val->pair->mark = 0;" to
            "val->pair->mark = 0; if (val->tv_type == TV_TIMEOUT) remove_timer(pool, val);",
    ),
)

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
        val patchDir = byedpiPatchDir.get().asFile.apply { mkdirs() }
        val patched = HashMap<String, File>()
        for ((name, edits) in byedpiEdits) {
            var text = File(byedpiSrcDir, name).readText()
            for ((from, to) in edits) {
                if (text.split(from).size != 2) {
                    throw GradleException("byedpi $name: expected exactly one occurrence of \"$from\". " +
                        "Upstream changed - re-check the patch (UPDATING.md).")
                }
                text = text.replace(from, to)
            }
            patched[name] = File(patchDir, name).apply { writeText(text) }
        }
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
            // proxy.c is our patched copy (DNS redirect to the in-app DoH resolver);
            // main.c and extend.c get the small edits above.
            cmd += sources.map {
                when {
                    it == "proxy.c" -> byedpiPatchedProxy.absolutePath
                    patched.containsKey(it) -> patched.getValue(it).absolutePath
                    else -> File(byedpiSrcDir, it).absolutePath
                }
            }
            val log = ByteArrayOutputStream()
            val result = execTool.ops.exec {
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
