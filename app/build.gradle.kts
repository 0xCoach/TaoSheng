import com.android.build.gradle.api.ApkVariantOutput
import java.util.Properties
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appChannel = providers.gradleProperty("channel").getOrElse("direct")
require(appChannel in setOf("direct", "store")) { "channel 必须为 direct 或 store：$appChannel" }
val storeBuild = appChannel == "store"
if (storeBuild) layout.buildDirectory.set(layout.projectDirectory.dir("build/store"))

fun strategyKey(property: String): String {
    val key = providers.gradleProperty(property).orElse("").get()
    require(key.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) { "策略公钥需为标准 Base64" }
    return "\"$key\""
}

// 完整版使用固定摘要的制品，支持本地缓存。普通源码构建仍可在没有模型缓存时编译。
val offlineRoot = providers.gradleProperty("offlineModels")
    .orElse(providers.environmentVariable("TAOSHENG_OFFLINE_MODELS")).orNull
val bundledDebug = offlineRoot != null
// 评测包可显式指定测试引擎。完整版只接受独立构建的 CPU 资产。
val voxProbe = providers.gradleProperty("voxNative").orNull
val voxCpu = providers.gradleProperty("voxCpuNative")
    .orElse(providers.environmentVariable("TAOSHENG_VOX_CPU_NATIVE")).orNull
val validating = project.hasProperty("localAsrValidation")
val voxDebug = validating && (voxProbe != null || voxCpu != null)
val voxRelease = !validating && voxCpu != null
require(voxProbe == null || (voxCpu == null && validating))
require(!voxDebug || (bundledDebug && !project.hasProperty("deviceProbe") && !storeBuild))

android {
    namespace = "app.resound"
    sourceSets.getByName("test").java.srcDir("../tools/ask-smoke/kotlin")
    sourceSets.getByName("main").java.srcDir("vendor/tinypinyin/java")
    for ((variant, enabled) in listOf("debug" to voxDebug, "release" to voxRelease)) {
        val target = sourceSets.getByName(variant)
        if (!enabled) {
            target.java.srcDir("src/standardAsr/java")
            continue
        }
        val root = rootProject.file(requireNotNull(voxCpu ?: voxProbe))
        val assets = root.resolve("assets/vox-asr")
        val required = setOf("encoder.mnn", "decoder.mnn", "joiner.mnn", "tokens.txt",
            "LICENSE", "NOTICE", "SDK-LICENSE", "SDK-NOTICE", "mnn-sherpa-third-party.txt")
        require(required.all { assets.resolve(it).isFile })
        require(root.resolve("jni/arm64-v8a/libtaosheng_vox.so").isFile)
        if (voxCpu != null) {
            require(root.resolve("engine.txt").readText().trim() == "cpu-dot-v1")
            require(assets.list()?.toSet() == required + "FlatBuffers-LICENSE")
            require(root.resolve("assets").list()?.toSet() == setOf("vox-asr"))
            require(root.resolve("jni/arm64-v8a").list()?.toSet() == setOf("libtaosheng_vox.so"))
        }
        target.java.srcDir("src/voxProbe/java")
        target.jniLibs.srcDir(root.resolve("jni"))
        target.assets.srcDir(root.resolve("assets"))
    }
    if (voxDebug) {
        sourceSets.getByName("testDebug").java.srcDir("src/voxProbe/test")
        sourceSets.getByName("androidTestDebug").java.srcDir("src/voxProbe/androidTest")
    }
    // 仅独立验证包包含本地生成的公开模型差量。
    val qnn8Assets = providers.gradleProperty("qnn8Assets").orNull
    if (qnn8Assets != null) {
        require(project.hasProperty("localAsrValidation"))
        sourceSets.getByName("debug").assets.srcDir(qnn8Assets)
    }
    val dualRoot = providers.gradleProperty("dualNative").orNull
    // 兼容旧版双图制品目录，只打包 SenseVoice 所需资源，排除旧环境音模型。
    androidResources { ignoreAssetsPatterns.add("env-htp") }
    val dualRelease = dualRoot != null && !project.hasProperty("localAsrValidation")
    if (dualRoot != null) {
        require(qnn8Assets == null && (dualRelease || (bundledDebug && project.hasProperty("localAsrValidation"))))
        val root = rootProject.file(dualRoot)
        require(root.resolve("jni/arm64-v8a/libtaosheng_dual.so").isFile && root.resolve("assets/dual-notices.txt").isFile)
        val target = sourceSets.getByName(if (dualRelease) "release" else "debug")
        target.jniLibs.srcDir(root.resolve("jni"))
        target.assets.srcDir(root.resolve("assets"))
    }
    val kirinRoot = providers.gradleProperty("kirinNative").orNull
    val kirinValidation = kirinRoot != null && dualRoot != null && bundledDebug && project.hasProperty("localAsrValidation")
    if (kirinRoot != null) {
        require(dualRelease || kirinValidation)
        val root = rootProject.file(kirinRoot)
        require(root.resolve("jni/arm64-v8a/libtaosheng_kirin.so").isFile &&
            root.resolve("jni/arm64-v8a/libhiai.so").isFile && root.resolve("assets/HiAI-notices.doc").isFile)
        val target = sourceSets.getByName(if (kirinValidation) "debug" else "release")
        target.jniLibs.srcDir(root.resolve("jni"))
        target.assets.srcDir(root.resolve("assets"))
    }
    // 仅无 ADB 云真机使用这个入口。普通构建不编译自测页。
    if (project.hasProperty("deviceProbe")) {
        require(dualRoot != null && bundledDebug && project.hasProperty("localAsrValidation"))
        sourceSets.getByName("debug").apply {
            manifest.srcFile("src/deviceProbe/AndroidManifest.xml")
            java.srcDir("src/deviceProbe/java")
        }
    }
    compileSdk = 36

    defaultConfig {
        applicationId = when {
            project.hasProperty("localAsrValidation") -> "app.resound.validation"
            // 官方额度真机联调：独立包名与正式版并装，不动用户数据（只在 debug 配合 -PofficialApi 使用）
            project.hasProperty("officialE2E") -> "app.resound.e2e"
            else -> "app.resound"
        }
        buildConfigField("String", "APP_CHANNEL", "\"$appChannel\"")
        buildConfigField("String", "OFFICIAL_API", "\"\"")
        // 使用 Room 导出的当前实体名，失效统计随 schema 自动更新。
        val schema = rootProject.file("shared/schemas/app.resound.data.CaptureDatabase").listFiles()!!
            .filter { it.extension == "json" }.maxBy { it.nameWithoutExtension.toInt() }
        val tables = Regex(""""tableName"\s*:\s*"([a-zA-Z0-9_]+)"""")
            .findAll(providers.fileContents(layout.projectDirectory.file(schema.relativeTo(projectDir).path)).asText.get())
            .map { it.groupValues[1] }.distinct().joinToString(",")
        resValue("string", "capture_diagnostic_tables", tables)
        minSdk = 29
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 155
        versionName = "0.10.1" + (providers.gradleProperty("previewNumber").orNull?.let {
            require(it.matches(Regex("[1-9][0-9]*"))) { "previewNumber 必须为正整数" }
            "-preview.$it"
        } ?: "")
        // 负责人手机长期装的“可采样版”：-Pprofileable 打开后电脑可用 simpleperf 等现场采样；
        // 包名、签名、版本号与正式版相同，覆盖安装不动数据。默认关闭，对外发布的包不带。
        manifestPlaceholders["profileableShell"] = providers.gradleProperty("profileable").isPresent.toString()
        // 只给小米 14 Pro 用：只打包 64 位 ARM 的原生库
        ndk { abiFilters += "arm64-v8a" }
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        jniLibs { useLegacyPackaging = true }
    }

    // 正式签名只放在负责人电脑上（~/.config/taosheng/signing.properties），不进仓库；
    // 其他人编译时找不到就退回调试签名，不影响编译
    val releaseSigning = File(System.getProperty("user.home"), ".config/taosheng/signing.properties")
        .takeIf { !providers.gradleProperty("skipSigningSecrets").map(String::toBoolean).getOrElse(false) && it.isFile }
        ?.let { file -> Properties().apply { file.inputStream().use { load(it) } } }
    signingConfigs {
        if (releaseSigning != null) create("release") {
            storeFile = File(releaseSigning.getProperty("storeFile"))
            storePassword = releaseSigning.getProperty("storePassword")
            keyAlias = releaseSigning.getProperty("keyAlias")
            keyPassword = releaseSigning.getProperty("keyPassword")
        }
    }

    // 升级前后核对数据的真机检查要与正式包同签名：-PtestBuildType=release
    testBuildType = (project.findProperty("testBuildType") as String?) ?: "debug"

    buildTypes {
        debug {
            if (voxDebug) applicationIdSuffix = ".vox"
            buildConfigField("boolean", "VOX_CPU", (voxDebug && voxCpu != null).toString())
            buildConfigField("boolean", "KIRIN_HIAI", kirinValidation.toString())
            buildConfigField("boolean", "QNN_DUAL", (dualRoot != null && !dualRelease).toString())
            buildConfigField("boolean", "BUNDLED_ASR", bundledDebug.toString())
            buildConfigField("boolean", "QNN_SHORT", (bundledDebug || qnn8Assets != null).toString())
            buildConfigField("String", "STRATEGY_PUBLIC_KEY", strategyKey("strategyDebugPublicKey"))
            val api = providers.gradleProperty("officialApi").orNull
            if (api != null) {
                val uri = URI(api)
                require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
                    uri.rawQuery == null && uri.rawFragment == null) { "officialApi 需要提供接口根地址" }
                buildConfigField("String", "OFFICIAL_API", "\"$api\"")
            }
        }
        release {
            buildConfigField("boolean", "VOX_CPU", voxRelease.toString())
            buildConfigField("boolean", "KIRIN_HIAI", (kirinRoot != null && dualRelease).toString())
            buildConfigField("boolean", "QNN_DUAL", dualRelease.toString())
            buildConfigField("boolean", "BUNDLED_ASR", "true")
            buildConfigField("boolean", "QNN_SHORT", "true")
            buildConfigField("String", "STRATEGY_PUBLIC_KEY", strategyKey("strategyReleasePublicKey"))
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (releaseSigning != null) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    testOptions.unitTests.all { test ->
        val run = System.getenv("TS_ASK_SMOKE_RUN").orEmpty()
        test.inputs.property("askSmokeRun", run)
        if (run.isNotBlank()) {
            val root = (System.getenv("TS_ASK_SMOKE_ROOT")?.let(::File)
                ?: File(System.getProperty("user.home"), "Developer/taosheng-testdata/ask-smoke")).canonicalFile
            val dir = File(root, run).canonicalFile
            require(dir.parentFile == root && dir.isDirectory)
            // 只在评测 worker 内连续录制。即使无法 attach，磁盘 chunk 仍留在私有运行目录。
            test.jvmArgs("-XX:+StartAttachListener", "-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints",
                "-XX:FlightRecorderOptions=stackdepth=128,maxchunksize=2m,repository=${dir.path}",
                "-XX:StartFlightRecording=name=ask-smoke,settings=profile,disk=true,maxage=10m,maxsize=64m")
        }
    }

    if (storeBuild) {
        applicationVariants.all {
            val type = buildType.name
            outputs.all { (this as ApkVariantOutput).outputFileName = "app-$type-store.apk" }
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.bouncycastle:bcprov-jdk18on:1.81") // Ed25519 在 minSdk 29 上也可验签
    implementation(project(":devices"))
    implementation(project(":shared"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0") // 与共用模块一致
    implementation("org.ahocorasick:ahocorasick:0.4.0") // 随包 TinyPinyin 的依赖
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("androidx.documentfile:documentfile:1.0.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("commons-io:commons-io:2.16.1")
    implementation("androidx.sqlite:sqlite-framework:2.6.2")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("androidx.work:work-testing:2.10.5")
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // 屏幕适配截图检查（Robolectric 在电脑上画界面，不需要模拟器）
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation("dev.chrisbanes.haze:haze:1.6.10")
    implementation("sh.calvin.reorderable:reorderable:2.4.3")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
}


// 卡 151：Ktor 引擎兼容现有 OkHttp；禁止传递依赖升级范围外网络组件。
configurations.configureEach {
    resolutionStrategy.force(
        "com.squareup.okhttp3:okhttp:4.12.0",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0",
        "org.jetbrains.kotlin:kotlin-stdlib:2.2.20",
    )
}

// 更新日志：打包时把仓库根目录的 CHANGELOG.md 复制进安装包，App 里“版本更新 → 更新日志”和更新后的“这次更新了什么”都读它，只维护一份
abstract class ChangelogAsset : DefaultTask() {
    @get:InputFile abstract val source: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @TaskAction fun copy() {
        val dir = output.get().asFile.apply { deleteRecursively(); mkdirs() }
        source.get().asFile.copyTo(File(dir, "CHANGELOG.md"), overwrite = true)
    }
}
val changelogAsset = tasks.register<ChangelogAsset>("changelogAsset") {
    source.set(rootProject.layout.projectDirectory.file("CHANGELOG.md"))
}
abstract class OfflineAssets : DefaultTask() {
    @get:Input abstract val offline: Property<Boolean>
    @get:LocalState abstract val cache: DirectoryProperty
    @get:Optional @get:InputFile abstract val bundle: RegularFileProperty
    @get:Optional @get:InputFile abstract val speaker: RegularFileProperty
    @get:InputFile abstract val script: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @TaskAction fun prepare() {
        val dir = output.get().asFile
        val staging = File(dir, "offline-asr")
        check(!staging.exists() || staging.deleteRecursively())
        val cmd = listOf("python3", script.get().asFile.path) + if (bundle.isPresent) {
            listOf(bundle.get().asFile.path, speaker.get().asFile.path, dir.path)
        } else {
            listOf(if (offline.get()) "--cached" else "--fetch", cache.get().asFile.path, dir.path)
        }
        check(ProcessBuilder(cmd).inheritIO().start().waitFor() == 0) { "内置模型校验或提取失败" }
    }
}
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(changelogAsset, ChangelogAsset::output)
        if (variant.buildType == "release" || bundledDebug) {
            val root = offlineRoot?.let { rootProject.file(it) }
            val localOnly = gradle.startParameter.isOffline
            val modelCache = layout.buildDirectory.dir("asr-cache/${variant.name}")
            val assetsTask = tasks.register<OfflineAssets>("offlineAssets" + variant.name.replaceFirstChar { it.uppercase() }) {
                offline.set(localOnly)
                cache.set(modelCache)
                if (root != null) {
                    bundle.set(root.resolve("TaoSheng-SenseVoiceSmall-INT8-CPU-QNN6-Kirin-v1.0.0.zip")
                        .takeIf { it.isFile } ?: root.resolve("SenseVoice-QNN6-Kirin-offline.zip"))
                    speaker.set(root.resolve("model.onnx").takeIf { it.isFile }
                        ?: root.resolve("sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"))
                }
                script.set(rootProject.file("tools/qnn8/offline_assets.py"))
            }
            variant.sources.assets?.addGeneratedSourceDirectory(assetsTask, OfflineAssets::output)
        }
        if (storeBuild) variant.sources.manifests.addStaticManifestFile("src/store/AndroidManifest.xml")
    }
}
