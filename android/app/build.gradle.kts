import com.github.triplet.gradle.androidpublisher.ResolutionStrategy
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.play.publisher)
}

fun intProperty(name: String) = providers.gradleProperty(name).get().toInt()

// Firebase's settings for the app, read from the project's google-services.json when it's there
// (-Povenlight.googleServices=<path>, by default ~/vault/ovenlight/google-services.json): no
// google-services plugin, and nothing copied into the repo. Without the file each is empty, and
// Ovenlight has no push address (FirebasePush).
val firebase: Map<String, String> = run {
    val path = providers.gradleProperty("ovenlight.googleServices").orElse(providers.systemProperty("user.home").map { "$it/vault/ovenlight/google-services.json" }).get()
    val text = providers.fileContents(layout.projectDirectory.file(path)).asText.orNull
    val json = text?.let { groovy.json.JsonSlurper().parseText(it) as Map<*, *> }
    val project = json?.get("project_info") as? Map<*, *>
    val client = (json?.get("client") as? List<*>)?.map { it as Map<*, *> }?.firstOrNull { client ->
        ((client["client_info"] as? Map<*, *>)?.get("android_client_info") as? Map<*, *>)?.get("package_name") == "com.snowyghost.ovenlight"
    }
    mapOf(
        "FIREBASE_PROJECT_ID" to project?.get("project_id"),
        "FIREBASE_SENDER_ID" to project?.get("project_number"),
        "FIREBASE_APP_ID" to (client?.get("client_info") as? Map<*, *>)?.get("mobilesdk_app_id"),
        "FIREBASE_API_KEY" to ((client?.get("api_key") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("current_key"),
    ).mapValues { (_, value) -> value?.toString().orEmpty() }
}

// A bundle signed for Play never ships without push: its build stops when any of Firebase's
// settings is missing. Debug builds, and unsigned release builds such as CI's, go without them.
val checkFirebase = tasks.register("checkFirebase") {
    val missing = firebase.filterValues { it.isEmpty() }.keys.sorted()
    val signed = providers.environmentVariable("PLAY_UPLOAD_KEYSTORE").isPresent
    doLast {
        if (signed && missing.isNotEmpty()) {
            throw GradleException(
                "No Firebase settings (${missing.joinToString()}), so this release would ship with push off: put google-services.json at " +
                    "~/vault/ovenlight/google-services.json, or name it with -Povenlight.googleServices=<path>",
            )
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkFirebase) }

// The Go core, which scripts/build-android-core.sh builds into libs/ (cached) before every
// build: arm64-v8a only unless the build includes a release variant, whatever its tasks are
// named (./gradlew test runs the release unit tests too), and the release set then.
val allAbis = objects.property<Boolean>().convention(false)
gradle.taskGraph.whenReady { allAbis.set(hasTask(":app:preReleaseBuild")) }
val buildCore = tasks.register<Exec>("buildCore") {
    workingDir = rootDir.parentFile
    commandLine("scripts/build-android-core.sh")
    val release = allAbis
    argumentProviders.add(CommandLineArgumentProvider { if (release.get()) emptyList() else listOf("--dev") })
    environment("JAVA_HOME", System.getProperty("java.home"))
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(buildCore) }

// The Go core's ABIs, as the release lists them (abiFilters). A release refuses a core without
// one of them: it would install on such a phone and crash at the core's start.
val coreAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val checkCoreAbis = tasks.register("checkCoreAbis") {
    dependsOn(buildCore)
    val aar = layout.projectDirectory.file("libs/ovenlight-core.aar")
    inputs.file(aar)
    val abis = coreAbis
    doLast {
        val entries = ZipFile(aar.asFile).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }
        val missing = abis.filter { "jni/$it/libgojni.so" !in entries }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "The Go core in libs/ has no ${missing.joinToString()}, so this release would crash on those phones: " +
                    "scripts/build-android-core.sh without --dev builds them",
            )
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkCoreAbis) }

// The e2e harness's test CA (android/e2e/e2e.sh makes it once, in test-ca/ beside the SDK),
// which only debug builds trust. Without it a throwaway one stands in, so a clean checkout
// builds.
abstract class DebugCa : DefaultTask() {
    @get:InputFiles
    abstract val source: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val resources: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun write() {
        val pem = resources.get().dir("raw").file("debug_ca.pem").asFile
        pem.parentFile.mkdirs()
        val ca = source.files.firstOrNull { it.isFile }
        if (ca != null) {
            ca.copyTo(pem, overwrite = true)
            return
        }
        val keystore = temporaryDir.resolve("throwaway.p12").apply { delete() }
        val keytool = "${System.getProperty("java.home")}/bin/keytool"
        exec.exec {
            commandLine(keytool, "-genkeypair", "-alias", "throwaway", "-keyalg", "EC", "-dname", "CN=Ovenlight throwaway test CA",
                "-validity", "1", "-keystore", keystore.path, "-storepass", "throwaway")
        }
        exec.exec { commandLine(keytool, "-exportcert", "-rfc", "-alias", "throwaway", "-keystore", keystore.path, "-storepass", "throwaway", "-file", pem.path) }
    }
}
val debugCa = tasks.register<DebugCa>("debugCa") {
    providers.environmentVariable("ANDROID_HOME").orNull?.let { source.from(File(it).resolveSibling("test-ca/ca.pem")) }
    resources = layout.buildDirectory.dir("generated/debugCa")
}
// Acknowledgements (decision 17): every license the app ships, written at build time. The
// Android libraries come from their POMs, grouped by license, and one the build doesn't
// recognize fails it; then the notices Google packs into its own libraries for the code they
// bundle (third_party_licenses.txt); the Go core's notices come from scripts/build-android-core.sh.
abstract class Acknowledgements : DefaultTask() {
    @get:Input
    abstract val modules: MapProperty<String, String>

    @get:InputFiles
    abstract val poms: ConfigurableFileCollection

    @get:InputFiles
    abstract val aars: ConfigurableFileCollection

    @get:InputFile
    abstract val apacheLicense: RegularFileProperty

    @get:InputFile
    abstract val coreNotices: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    private fun licenseOf(pom: File): String? {
        val text = pom.readText()
        val names = Regex("<license>.*?<name>(.*?)</name>", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1].trim() }.toList()
        val urls = Regex("<license>.*?<url>(.*?)</url>", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1].trim() }.toList()
        val all = (names + urls).joinToString(" ").lowercase()
        return when {
            // Each license of a module with two goes on the screen, so it's checked by hand (inherited).
            Regex("<license>").findAll(text).count() > 1 -> null
            "apache" in all -> "Apache License 2.0"
            // Google Play services' client libraries, under Firebase Cloud Messaging.
            "android software development kit license" in all -> "Android Software Development Kit License (https://developer.android.com/studio/terms)"
            else -> null
        }
    }

    // Modules whose POM leaves the license to a parent POM, names two, or names one only its own notice covers, each checked by hand.
    private val inherited = mapOf(
        "com.google.guava:listenablefuture" to "Apache License 2.0", // guava-parent
        "com.google.auto.value:auto-value-annotations" to "Apache License 2.0", // auto-parent
        "com.google.zxing:core" to "Apache License 2.0", // zxing-parent
        "androidx.camera:camera-core" to "Apache License 2.0, with libyuv under the BSD 3-Clause License (below)", // licenses/libyuv.txt
        "androidx.datastore:datastore-preferences-external-protobuf" to "BSD 3-Clause License (Protocol Buffers, below)", // licenses/protobuf.txt
    )

    @TaskAction
    fun write() {
        val byPom = poms.files.associateBy { it.name }
        val byLicense = sortedMapOf<String, MutableList<String>>()
        val unknown = mutableListOf<String>()
        for ((module, pomName) in modules.get().toSortedMap()) {
            // A BOM, or a multiplatform module's root, ships no code of its own.
            if (byPom[pomName]?.readText()?.contains("<packaging>pom</packaging>") == true) continue
            val license = byPom[pomName]?.let(::licenseOf) ?: inherited[module.substringBeforeLast(':')]
            if (license == null) unknown += module else byLicense.getOrPut(license) { mutableListOf() } += module
        }
        if (unknown.isNotEmpty()) throw GradleException("No license Acknowledgements recognizes for: ${unknown.joinToString()}")
        val folder = assets.get().dir("licenses").asFile.apply { mkdirs() }
        folder.resolve("android-libraries.txt").writeText(buildString {
            append("Android libraries\n=================\n\n")
            for ((license, list) in byLicense) {
                append("$license:\n")
                list.forEach { append("  $it\n") }
                append("\n")
            }
            append(
                "OkHttp's PublicSuffixDatabase.list is compiled from the Public Suffix List " +
                    "(https://publicsuffix.org/list/public_suffix_list.dat), under the Mozilla Public License 2.0 " +
                    "(https://mozilla.org/MPL/2.0/). ZXing includes code from Barcode4J, Copyright 2002-2010 Jeremias Märki " +
                    "and Copyright 2005-2006 Dietmar Bürkle.\n\n",
            )
            append("Apache License 2.0\n------------------\n\n")
            append(apacheLicense.get().asFile.readText())
            // Each text once, under the names of everything it covers: a name can come with a different text in another library.
            // start and length are byte offsets into the .txt.
            val covered = mutableMapOf<String, java.util.SortedSet<String>>()
            for (aar in aars.files) ZipFile(aar).use { zip ->
                val index = zip.getEntry("third_party_licenses.json") ?: return@use
                val text = zip.getInputStream(zip.getEntry("third_party_licenses.txt")).readBytes()
                @Suppress("UNCHECKED_CAST")
                val entries = groovy.json.JsonSlurper().parse(zip.getInputStream(index)) as Map<String, Map<String, Int>>
                for ((name, at) in entries) covered.getOrPut(String(text, at.getValue("start"), at.getValue("length"), Charsets.UTF_8).trimEnd().lines().dropWhile(String::isBlank).joinToString("\n")) { sortedSetOf() } += name
            }
            for ((text, names) in covered.entries.sortedBy { it.value.joinToString() }) {
                val heading = names.joinToString()
                append("\n\n$heading\n${"=".repeat(heading.length)}\n\n$text\n")
            }
        })
        coreNotices.get().asFile.copyTo(folder.resolve("go-core.txt"), overwrite = true)
    }
}
val acknowledgements = tasks.register<Acknowledgements>("acknowledgements") {
    dependsOn(buildCore)
    val runtime = configurations.named("releaseRuntimeClasspath")
    val ids = runtime.map { configuration ->
        configuration.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
    }
    modules = ids.map { list -> list.associate { "${it.group}:${it.module}:${it.version}" to "${it.module}-${it.version}.pom" } }
    poms.from(ids.map { list ->
        dependencies.createArtifactResolutionQuery().forComponents(list)
            .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java).execute()
            .resolvedComponents.flatMap { component ->
                component.getArtifacts(MavenPomArtifact::class.java).mapNotNull { (it as? ResolvedArtifactResult)?.file }
            }
    })
    // The Android libraries themselves, as published: a JAR has no such notices.
    aars.from(runtime.map { configuration ->
        configuration.incoming.artifactView {
            lenient(true)
            attributes { attribute(Attribute.of("artifactType", String::class.java), "aar") }
        }.files
    })
    apacheLicense = rootProject.layout.projectDirectory.file("../LICENSE")
    coreNotices = layout.projectDirectory.file("libs/THIRD_PARTY_NOTICES.txt")
    assets = layout.buildDirectory.dir("generated/acknowledgements")
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(debugCa, DebugCa::resources)
    }
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(acknowledgements, Acknowledgements::assets)
    }
}

android {
    namespace = "com.snowyghost.ovenlight"
    compileSdk = intProperty("ovenlight.compileSdk")
    buildToolsVersion = providers.gradleProperty("ovenlight.buildTools").get()
    ndkVersion = providers.gradleProperty("ovenlight.ndkVersion").get()

    defaultConfig {
        applicationId = "com.snowyghost.ovenlight"
        minSdk = intProperty("ovenlight.minSdk")
        targetSdk = providers.gradleProperty("targetSdk").orNull?.toInt() ?: intProperty("ovenlight.targetSdk")
        // Play gives every upload its versionCode (the highest on any track plus one).
        versionCode = 1
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The Go core's. A library built for any other (AndroidX ships x86) would let a phone
        // install Ovenlight without its core.
        ndk { abiFilters += coreAbis }
        for ((name, value) in firebase) buildConfigField("String", name, "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }

    // The upload key, from ship-play's environment. Without it a release build is unsigned,
    // as CI's are.
    val uploadKeystore = providers.environmentVariable("PLAY_UPLOAD_KEYSTORE").orNull
    if (uploadKeystore != null) {
        // The configuration cache would keep the password on disk, and a Kotlin daemon would
        // hold it in its environment for hours after the build.
        if (gradle.startParameter.isConfigurationCacheRequested) {
            throw GradleException("Sign release builds with --no-configuration-cache")
        }
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            compilerExecutionStrategy = org.jetbrains.kotlin.gradle.tasks.KotlinCompilerExecutionStrategy.IN_PROCESS
        }
        signingConfigs.create("upload") {
            storeFile = file(uploadKeystore)
            storeType = "pkcs12"
            storePassword = providers.environmentVariable("PLAY_UPLOAD_PASSWORD").get()
            keyAlias = "upload"
            keyPassword = storePassword
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("upload")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // -Pminify shrinks the debug build as release is shrunk, so the e2e harness can run
        // what R8 leaves with src/debug's launch extras and test CA.
        debug {
            if (providers.gradleProperty("minify").isPresent) {
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Robolectric runs the screens' Compose tests and Android's image decoding on the JVM.
    testOptions.unitTests.isIncludeAndroidResources = true

    // Fakes shared by the JVM and device tests.
    sourceSets["test"].kotlin.directories += "src/sharedTest/kotlin"
    sourceSets["androidTest"].kotlin.directories += "src/sharedTest/kotlin"

    lint {
        warningsAsErrors = true
        abortOnError = true
        // The pins move only with the plan, and these checks ask the network.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable")
        // A false positive: coreAbis holds x86_64, and scripts/verify-bundle.sh requires it in the bundle.
        disable += "ChromeOsAbiSupport"
    }

    bundle {
        // englishQuantity reads Locale.US at runtime; the base keeps every library translation, so no split is ever missing.
        language { enableSplit = false }
    }
}

// Only for the versionCode ship-play's bundleRelease takes from Play, one past the highest
// on any track, with the service account's key file named by PLAY_CREDENTIALS. Without the
// variable the plugin's tasks stay off. Uploads go through ship-play's own edit, never the
// plugin's publish tasks, which would commit every change waiting in Play Console.
play {
    val credentials = providers.environmentVariable("PLAY_CREDENTIALS").orNull
    enabled = credentials != null
    credentials?.let { serviceAccountCredentials = file(it) }
    resolutionStrategy = ResolutionStrategy.AUTO
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

// Robolectric's Android runtimes, the jars alone (see robolectricJars). Each is another
// version of one module, of which a configuration keeps only the newest, so each SDK has its
// own.
val robolectricRuntimes = mapOf(
    29 to libs.robolectric.sdk29,
    30 to libs.robolectric.sdk30,
    34 to libs.robolectric.sdk34,
    35 to libs.robolectric.sdk35,
    36 to libs.robolectric.sdk36,
).map { (sdk, runtime) ->
    configurations.create("robolectricRuntime$sdk") {
        isCanBeConsumed = false
        isTransitive = false
        dependencies.addLater(runtime)
    }
}

dependencies {
    implementation(files("libs/ovenlight-core.aar"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.browser)
    // The invite scanner: CameraX's picture, read with ZXing (decision 6).
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.compose)
    implementation(libs.zxing.core)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    // Pilot Light's notifications and wakes, started only once a computer has something to send.
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    // Pilot Light bought on Google Play: the client connects only when the person opens it or restores.
    implementation(libs.play.billing)
    constraints {
        implementation(libs.androidx.fragment) { because("Play services ask for Fragment 1.1.0, from before activity results worked") }
    }

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.compose.ui.test.junit4.accessibility)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
}

// Robolectric's Android runtimes come through Gradle, which the CI cache keeps, and the unit
// tests run them offline from build/robolectric, where they keep their Maven names. A test
// run downloads nothing, and an SDK missing from the list fails with "Unable to locate
// dependency".
val robolectricJars = tasks.register<Sync>("robolectricJars") {
    from(robolectricRuntimes)
    into(layout.buildDirectory.dir("robolectric"))
}

// The connector's wire fixtures, which the wire test decodes, its push and mailbox vectors,
// whose messages, manifests and body the push and mailbox tests take, and its mailbox
// simulator's traces, which they replay, so a connector change that breaks Android fails the
// same push.
tasks.withType<Test>().configureEach {
    val wire = rootProject.layout.projectDirectory.dir("../connector/testdata/wire")
    inputs.dir(wire).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ovenlight.wireDir", wire.asFile.absolutePath)
    val push = rootProject.layout.projectDirectory.file("../connector/testdata/push/vectors.json")
    inputs.file(push).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ovenlight.pushVectors", push.asFile.absolutePath)
    val mailbox = rootProject.layout.projectDirectory.file("../connector/testdata/mailbox/vectors.json")
    inputs.file(mailbox).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ovenlight.mailboxVectors", mailbox.asFile.absolutePath)
    val traces = rootProject.layout.projectDirectory.file("../connector/testdata/mailbox/traces.json")
    inputs.file(traces).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ovenlight.mailboxTraces", traces.asFile.absolutePath)
    inputs.files(robolectricJars).withPathSensitivity(PathSensitivity.NAME_ONLY)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric").get().asFile.absolutePath)
    // Robolectric reaches into FileDescriptor to fake Android's shared memory.
    jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED", "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
    // -Povenlight.clockShiftDays=365 runs them a year ahead on java.time's clock (clockshift).
    providers.gradleProperty("ovenlight.clockShiftDays").orNull?.let { days ->
        val agent = rootProject.layout.projectDirectory.file("clockshift/build/libs/clockshift.jar")
        dependsOn(":clockshift:jar")
        inputs.file(agent)
        jvmArgs("-javaagent:" + agent.asFile.absolutePath + "=" + days)
    }
}
