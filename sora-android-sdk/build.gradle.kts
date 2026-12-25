import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.dokka)
    alias(libs.plugins.ktlint)
}

group = "com.github.shiguredo"

val gitRevision =
    runCatching {
        val process =
            ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                .directory(rootProject.projectDir)
                .redirectErrorStream(true)
                .start()
        val exitCode = process.waitFor()
        val output =
            process
                .inputStream
                .bufferedReader()
                .use { it.readText() }
                .trim()
        if (exitCode == 0) {
            output
        } else {
            logger.warn("Failed to resolve Git revision, exit code $exitCode${if (output.isNotEmpty()) ": $output" else ""}")
            "unknown"
        }
    }.getOrElse { error ->
        logger.warn("Failed to resolve Git revision", error)
        "unknown"
    }

android {
    compileSdk =
        libs.versions.compileSdk
            .get()
            .toInt()

    defaultConfig {
        minSdk =
            libs.versions.minSdk
                .get()
                .toInt()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "REVISION", "\"$gitRevision\"")
        // JitPack のタグの接頭辞を除き、接続時のバージョン情報を従来の形式に揃える。
        buildConfigField("String", "LIBWEBRTC_VERSION", "\"${libs.versions.libwebrtc.get().removePrefix("m")}\"")
        buildConfigField("String", "TEST_SIGNALING_URL", "\"${System.getenv("TEST_SORA_SIGNALING_URL") ?: ""}\"")
        buildConfigField("String", "TEST_SECRET_KEY", "\"${System.getenv("TEST_SECRET_KEY") ?: ""}\"")
        buildConfigField("String", "TEST_CHANNEL_ID_PREFIX", "\"${System.getenv("TEST_CHANNEL_ID_PREFIX") ?: ""}\"")
        buildConfigField("String", "TEST_CHANNEL_ID_SUFFIX", "\"${System.getenv("TEST_CHANNEL_ID_SUFFIX") ?: ""}\"")
    }

    lint {
        targetSdk =
            libs.versions.targetSdk
                .get()
                .toInt()
    }

    sourceSets {
        // kotlin-android プラグインがソースディレクトリを自動設定するため、手動設定は不要
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.javaCompatibility.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.javaCompatibility.get())
    }

    buildFeatures {
        // AGP 8.0 からデフォルトで false になった
        // このオプションが true でないと、defaultConfig に含まれている
        // buildConfigField オプションが無効になってしまうため、true に設定する
        // 参考: https://developer.android.com/build/releases/past-releases/agp-8-0-0-release-notes#default-changes
        buildConfig = true
    }

    buildTypes {
        // Android Studio でのデバッグビルドタイプはデフォルトで debuggable true としてビルドされるため
        // AGP Upgrade Assistant によって debug ブロックは削除された。
        getByName("release") {
        }
    }

    publishing {
        // JitPack が Kotlin DSL に対して誤った publishing 設定を補完しないよう、
        // 公開対象の variant を明示する。
        singleVariant("release")
    }

    testOptions {
        targetSdk =
            libs.versions.targetSdk
                .get()
                .toInt()
        unitTests.isIncludeAndroidResources = true

        managedDevices {
            localDevices {
                // macOS arm64 の self-hosted runner で利用する Gradle Managed Device。
                // ホストが arm64 のため、arm64-v8a system image が選択される前提で構成する。
                create("pixelApi35") {
                    device = "Pixel 7"
                    apiLevel = 35
                    systemImageSource = "google"
                    require64Bit = true
                }
            }
        }
    }

    // AGP 8.0 からモジュールレベルの build script 内に namespace が必要になった
    // 参考: https://developer.android.com/build/releases/past-releases/agp-8-0-0-release-notes#namespace-dsl
    namespace = "jp.shiguredo.sora.sdk"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    finalizedBy("ktlintFormat")
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvmTarget.get()))
    }
}

tasks.register("pixelApi35AndroidE2ETest") {
    group = "verification"
    description = "Run Android E2E tests on the pixelApi35 managed device."
    dependsOn(":sora-android-sdk:pixelApi35DebugAndroidTest")
}

dokka {
    // デフォルトの出力先は "${buildDir}/dokka/html". 変更したいときにコメントアウトを行う.
    // outputDirectory.set(File("${buildDir}/dokka/html"))
    moduleName.set("sora-android-sdk")
    // "default" を指定すると $USER_HOME/.cache/dokka を使用するとあるが実際には "${projectDir}/default" を見てしまうのでコメントアウトしている.
    // cacheRoot.set(file("default"))

    dokkaSourceSets {
        // AGP 9 系では Dokka が Android / Kotlin のソースセットを自動解決できず、
        // sourceSets が空になることがあるため、main を明示的に定義する。
        register("main") {
            sourceRoots.from(files("src/main/kotlin"))
        }

        configureEach {
            reportUndocumented.set(true)
            includes.from(files("packages.md"))

            sourceLink {
                localDirectory.set(file("src/main/kotlin"))
                remoteUrl.set(uri("https://github.com/shiguredo/sora-android-sdk/tree/master/sora-android-sdk/src/main/kotlin"))
                remoteLineSuffix.set("#L")
            }
        }
    }
}

ktlint {
    // ktlint バージョンは以下の理由によりハードコーディングしている
    // - Gradleの設計上の制限: プラグイン設定の評価タイミングが早すぎる
    // - ktlint-gradleプラグインの仕様: 動的な値の解決に対応していない
    // - Version Catalogの制約: プラグイン設定フェーズでは利用不可
    version.set("1.7.1")
    android.set(false)
    outputToConsole.set(true)
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.CHECKSTYLE)
    }
    ignoreFailures.set(false)
}

dependencies {
    // Kotlin BOMで整合性を保証
    implementation(platform(libs.kotlin.bom))

    api(libs.webrtc.build)

    // required by "signaling" part
    implementation(libs.gson)
    implementation(libs.okhttp)
    // kotlinx.coroutines requires kotlin 2.1.0
    implementation(libs.kotlinx.coroutines.android)

    // required by "rtc" part
    implementation(libs.bundles.reactive)

    testImplementation(libs.bundles.testBase)
    testImplementation(libs.robolectric) {
        exclude(group = "com.google.auto.service", module = "auto-service")
    }

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)

    // E2E テスト終了後に LeakCanary でメモリリークを検査する。
    // SDK の debug variant を利用するアプリへ依存を伝播させないため androidTest に限定する。
    androidTestImplementation(libs.leakcanary.android)
    androidTestImplementation(libs.leakcanary.android.instrumentation)
}

configurations.all {
    resolutionStrategy {
        cacheDynamicVersionsFor(0, "seconds")
        cacheChangingModulesFor(0, "seconds")
    }
}

tasks.register<Jar>("sourcesJar") {
    // classifier は archiveClassifier に置き換えられた
    // https://docs.gradle.org/7.6/dsl/org.gradle.api.tasks.bundling.Jar.html#org.gradle.api.tasks.bundling.Jar:classifier
    archiveClassifier.set("sources")
    from("src/main/kotlin", "src/main/java")
}

tasks.whenTaskAdded {
    // kotlin 1.9 に上げたタイミングで、JitPack で generateMetadataFileForSora-android-sdkPublication が
    // sourcesJar より先に実行されるようになってしまい ビルドエラーが発生した。
    // 、generateMetadataFileForSora-android-sdkPublication は sourcesJar の出力を使用するためである。
    // この問題に対処するために、generateMetadataFileForSora-android-sdkPublication が sourcesJar に依存していることを明示的に宣言する。
    if (name == "generateMetadataFileForSora-android-sdkPublication") {
        dependsOn("sourcesJar")
    }
}

artifacts {
    archives(tasks.getByName("sourcesJar"))
}
