import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The two download-site addresses and the catalog signing public key stay out of the
// repository (doc/runtime.md): the build reads them from Gradle properties or environment
// variables. A build without sites ships no sites and hides download entries; a build
// with sites but no key could never verify a catalog, so it fails instead.
// These values arrive as plain text; BuildConfig fields are Java string literals, so
// quotes and backslashes must be escaped before interpolation.
fun javaStringLiteral(value: String) = buildString {
    append('"')
    value.forEach { c ->
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
    append('"')
}

/**
 * The catalog key is injected as Base64 X.509 like the site addresses stay out of the
 * repository; a key that decodes but sits on the wrong curve would build fine and then
 * fail every signature check at run time, so the format is checked here at
 * configuration time. The curve comparison mirrors CatalogStore.isSecp384r1 — app code
 * cannot run this early, so the same domain-parameter check is repeated.
 */
fun checkCatalogPublicKey(key: String) {
    val ecKey = runCatching {
        KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getMimeDecoder().decode(key.trim())),
        ) as? ECPublicKey
    }.getOrNull()
    if (ecKey == null || !isSecp384r1(ecKey)) {
        throw GradleException(
            "catalogPublicKey is not a Base64 X.509 EC public key on the secp384r1 " +
                "curve; see \"Download site and catalog\" in doc/runtime.md."
        )
    }
}

private val P384_FIELD_P = BigInteger(
    "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFE" +
        "FFFFFFFF0000000000000000FFFFFFFF",
    16,
)
private val P384_A = BigInteger(
    "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFE" +
        "FFFFFFFF0000000000000000FFFFFFFC",
    16,
)
private val P384_B = BigInteger(
    "B3312FA7E23EE7E4988E056BE3F82D19181D9C6EFE814112" +
        "0314088F5013875AC656398D8A2ED19D2A85C8EDD3EC2AEF",
    16,
)
private val P384_GX = BigInteger(
    "AA87CA22BE8B05378EB1C71EF320AD746E1D3B628BA79B98" +
        "59F741E082542A385502F25DBF55296C3A545E3872760AB7",
    16,
)
private val P384_GY = BigInteger(
    "3617DE4A96262C6F5D9E98BF9292DC29F8F41DBD289A147C" +
        "E9DA3113B5F0B8C00A60B1CE1D7E819D7A431D7C90EA0E5F",
    16,
)
private val P384_ORDER = BigInteger(
    "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF" +
        "C7634D81F4372DDF581A0DB248B0A77AECEC196ACCC52973",
    16,
)

private fun isSecp384r1(key: ECPublicKey): Boolean {
    val params = key.params ?: return false
    val field = params.curve.field as? ECFieldFp ?: return false
    val generator = params.generator
    return field.fieldSize == 384 &&
        field.p == P384_FIELD_P &&
        params.curve.a == P384_A &&
        params.curve.b == P384_B &&
        params.order == P384_ORDER &&
        generator.affineX == P384_GX &&
        generator.affineY == P384_GY
}

val downloadSitePrimary = providers.gradleProperty("downloadSitePrimary")
    .orElse(providers.environmentVariable("ZT_DOWNLOAD_SITE_PRIMARY"))
    .orElse("")
val downloadSiteMirror = providers.gradleProperty("downloadSiteMirror")
    .orElse(providers.environmentVariable("ZT_DOWNLOAD_SITE_MIRROR"))
    .orElse("")
val catalogPublicKey = providers.gradleProperty("catalogPublicKey")
    .orElse(providers.environmentVariable("ZT_CATALOG_PUBLIC_KEY"))
    .orElse("")
// The problem-report endpoint stays out of the repository the same way (doc/runtime.md):
// a build without it hides every "Send report" entry and saves no crash reports.
val problemReportUrl = providers.gradleProperty("problemReportUrl")
    .orElse(providers.environmentVariable("ZT_PROBLEM_REPORT_URL"))
    .orElse("")
val signingDigests = providers.gradleProperty("signingDigests")
    .orElse(providers.environmentVariable("ZT_SIGNING_DIGESTS"))
    .orElse("")

if (
    (downloadSitePrimary.get().isNotBlank() || downloadSiteMirror.get().isNotBlank() ||
        problemReportUrl.get().isNotBlank()) &&
    signingDigests.get().isBlank()
) {
    throw GradleException(
        "Online services are configured but signingDigests is not. Set the Gradle property " +
            "signingDigests or the environment variable ZT_SIGNING_DIGESTS."
    )
}

// Sites without the key would ship a build whose catalogs can never verify; fail at
// configuration time so the missing piece is named instead of breaking downloads later.
if (
    (downloadSitePrimary.get().isNotBlank() || downloadSiteMirror.get().isNotBlank()) &&
    catalogPublicKey.get().isBlank()
) {
    throw GradleException(
        "A download site is configured but the catalog public key is not. " +
            "Set the Gradle property catalogPublicKey (for example in " +
            "~/.gradle/gradle.properties) or the environment variable " +
            "ZT_CATALOG_PUBLIC_KEY to the Base64 X.509 public key that verifies " +
            "catalog.json.sig; see \"Download site and catalog\" in doc/runtime.md."
    )
}

// A present-but-malformed key fails the same way at run time — every signature check
// returns false and the catalog reads Unreachable — so the format is validated here
// too, next to the missing-key check.
if (
    (downloadSitePrimary.get().isNotBlank() || downloadSiteMirror.get().isNotBlank()) &&
    catalogPublicKey.get().isNotBlank()
) {
    checkCatalogPublicKey(catalogPublicKey.get())
}

android {
    namespace = "dev.zerotermux"
    compileSdk = 37
    compileSdkMinor = 1
    // The one NDK pin for the whole build: externalNativeBuild below and
    // tools/upstream.py prepare (which reads this value) share a toolchain.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.zerotermux"
        minSdk = 26
        targetSdk = 35
        versionCode = 8
        versionName = "1.1.1"
        ndk {
            abiFilters += "arm64-v8a"
        }
        // The app ships English plus the locales i18n.py manages; keeping only those
        // qualifiers stops vendored resources (termlib's 46 locales) from widening the
        // resource table — and MissingTranslation's locale set — past what is translated.
        // "en" stays out on purpose: the default values/ directory already is English.
        resourceConfigurations += setOf("zh", "fr", "in", "ja", "ko")
        buildConfigField("String", "DOWNLOAD_SITE_PRIMARY", javaStringLiteral(downloadSitePrimary.get()))
        buildConfigField("String", "DOWNLOAD_SITE_MIRROR", javaStringLiteral(downloadSiteMirror.get()))
        buildConfigField("String", "CATALOG_PUBLIC_KEY", javaStringLiteral(catalogPublicKey.get()))
        buildConfigField("String", "PROBLEM_REPORT_URL", javaStringLiteral(problemReportUrl.get()))
        buildConfigField("String", "SIGNING_DIGESTS", javaStringLiteral(signingDigests.get()))
        // The native checks are a bare Instrumentation; no androidx.test dependency is added for them.
        testInstrumentationRunner = "dev.zerotermux.terminal.NativeChecksInstrumentation"
    }

    // libztpty.so: the local pseudo-terminal behind terminal/data/PtyProcess.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "DEBUG_TOOLS", "true")
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "DEBUG_TOOLS", "false")
        }
    }

    packaging {
        jniLibs {
            // PRoot and its loader must exist as files in the native library directory to run.
            useLegacyPackaging = true
        }
    }

    sourceSets {
        getByName("main") {
            // tools/upstream.py prepare emits termlib's patched Kotlin sources and
            // resources here (gitignored); the dirs are absent until prepare has run.
            // Built-in Kotlin only picks .kt files up through kotlin.directories.
            kotlin.directories += "build/upstream-src/termlib/java"
            res.srcDir("build/upstream-src/termlib/res")
        }
        getByName("test") {
            // The official Termux emulator at the pinned commit (upstream/termux-app.json),
            // the reference the parity tests compare against. Unit tests only: nothing
            // from this folder reaches the APK.
            java.srcDir("build/upstream-src/termux-app-emulator/java")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // Installs the baseline profiles that Compose libraries ship, so scrolling is precompiled instead of JIT-warmed.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // ConnectBot's SSH library: the client for connections (its types stay inside ssh/data), and
    // OpenSSH/PEM private keys with SSH wire-format signatures for the key store. Its Ed25519
    // engine runs on API levels below the platform's own Ed25519 (API 33+).
    implementation("org.connectbot.sshlib:sshlib:0.6.11")
    implementation("com.google.crypto.tink:tink:1.24.0")
    // termlib logs through slf4j; sshlib exposes it only at runtime, so the app declares it
    // for the compile classpath the in-app termlib sources need.
    implementation("org.slf4j:slf4j-api:2.0.20")
    // termlib's AAR pulled core-ktx 1.19.1 transitively; with the source build that edge is
    // gone and the graph would fall back to 1.19.0, so keep the version explicitly.
    implementation("androidx.core:core-ktx:1.19.1")
    // Rootfs images are tar archives, often xz-compressed: commons-compress reads tar (and gz),
    // tukaani decodes xz. Apache-2.0 and 0BSD.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    // Backup export compresses with zstd (multi-worker frames); BSD-2-Clause. The app takes
    // the AAR so the native library lands in jni/; JVM unit tests use the plain jar.
    implementation("com.github.luben:zstd-jni:1.5.7-28@aar")
    testImplementation("com.github.luben:zstd-jni:1.5.7-28")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    // Android ships org.json, but unit tests run on the JVM against empty stubs; this is the real one.
    testImplementation("org.json:json:20260814")
    // Local SSH server for connector tests; eddsa gives it Ed25519 keys on any JDK.
    testImplementation("net.i2p.crypto:eddsa:0.3.0")
    testImplementation("org.apache.sshd:sshd-core:2.20.1")
    // The same MINA server also answers SFTP for the sync store tests; Apache-2.0.
    testImplementation("org.apache.sshd:sshd-sftp:2.20.1")
    // Without a binding the MINA server logs nothing, which makes test failures opaque.
    testImplementation("org.slf4j:slf4j-simple:2.0.20")
    // JSON Schema draft 2020-12 validation for doc/schema/*.schema.json in tests; Apache-2.0
    // and test-scoped only, so it never ships. everit-json-schema stops at draft-07, and the
    // 2.x line rewrote the API, so tests pin the 1.x JsonSchemaFactory one.
    testImplementation("com.networknt:json-schema-validator:1.5.9")
    // Sync transports need HTTP methods HttpURLConnection refuses (MKCOL, PROPFIND); OkHttp is
    // the standard client for arbitrary methods, Apache-2.0.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

/**
 * Requires every Markdown document in the repository to exist in both Chinese and English, as
 * "Text and languages" in doc/design.md requires: either as a pair (name.md and name.en.md) or as
 * one file carrying both languages. A file counts as bilingual when, outside fenced code, at least
 * 30% of its prose lines are Chinese (contain a CJK ideograph) and at least 30% are English (no
 * CJK and at least five Latin words once inline code, link targets and URLs are removed).
 * Single-language documents measure under 5% for the other language, so the margin is wide.
 * Kept as a plain task with declared inputs so it also runs under the configuration cache.
 */
abstract class CheckDocsTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val documents: ConfigurableFileCollection

    @get:Internal
    abstract val repositoryRoot: Property<File>

    @TaskAction
    fun run() {
        val root = repositoryRoot.get()
        val problems = mutableListOf<String>()
        val paths = documents.files
            .map { root.toPath().relativize(it.toPath()).toString().replace('\\', '/') }
            .filter { it.endsWith(".md") }
            .sorted()

        val readmeFile = File(root, "README.md")
        val localizedReadmes = paths.filter { it.startsWith("doc/readme/README.") && it.endsWith(".md") }
        if (readmeFile.isFile && localizedReadmes.isNotEmpty()) {
            val baseShape = documentShape(readmeFile)
            if (baseShape.contentLines == 0) {
                problems += "README.md: document has no content"
            }
            if (!File(root, "doc/readme/README.zh.md").isFile) {
                problems += "README.md -> doc/readme/README.zh.md"
            }
            localizedReadmes.forEach { path ->
                val shape = documentShape(File(root, path))
                if (shape.contentLines == 0) {
                    problems += "$path: document has no content"
                } else if (shape.headings != baseShape.headings) {
                    problems += "README.md and $path: heading counts differ " +
                        "(${baseShape.headings} vs ${shape.headings})"
                }
            }
        }

        val skipForReadmeGroup = if (localizedReadmes.isNotEmpty()) {
            localizedReadmes.toSet() + "README.md"
        } else {
            emptySet()
        }

        paths
            .filterNot { it in skipForReadmeGroup }
            .forEach { path ->
                val counterpart = if (path.endsWith(".en.md")) {
                    path.removeSuffix(".en.md") + ".md"
                } else {
                    path.removeSuffix(".md") + ".en.md"
                }
                val other = File(root, counterpart)
                val self = File(root, path)
                if (other.isFile) {
                    // Each pair is checked once, from the base file's side.
                    if (!path.endsWith(".en.md")) {
                        val mine = documentShape(self)
                        val theirs = documentShape(other)
                        if (mine.contentLines == 0 || theirs.contentLines == 0) {
                            problems += "$path and $counterpart: a document has no content"
                        } else if (mine.headings != theirs.headings) {
                            problems += "$path and $counterpart: heading counts differ " +
                                "(${mine.headings} vs ${theirs.headings})"
                        }
                    }
                } else if (!isBilingual(self)) {
                    problems += "$path -> $counterpart"
                }
            }
        if (problems.isEmpty()) {
            logger.lifecycle("checkDocs: every document has both language versions")
        } else {
            throw GradleException(
                "Document problems. Add the other language as a name.md / name.en.md " +
                    "pair, or write both languages in the one file (see Text and languages in " +
                    "doc/design.md); paired files must both carry content and matching " +
                    "structure:\n" + problems.joinToString("\n") { "  $it" }
            )
        }
    }

    private data class DocumentShape(val headings: Int, val contentLines: Int)

    /** Headings and prose lines outside fenced code, so empty shells cannot pass. */
    private fun documentShape(file: File): DocumentShape {
        var inFence = false
        var headings = 0
        var content = 0
        file.forEachLine { line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
            } else if (!inFence && line.isNotBlank()) {
                content++
                if (line.trimStart().startsWith("#")) headings++
            }
        }
        return DocumentShape(headings, content)
    }

    private fun isBilingual(file: File): Boolean {
        val cjk = Regex("[\u4e00-\u9fff]")
        val noise = Regex("`[^`]*`|\\]\\([^)]*\\)|https?://\\S+")
        val word = Regex("[A-Za-z]{2,}")
        var chinese = 0
        var english = 0
        var inFence = false
        file.forEachLine { line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
            } else if (!inFence) {
                val text = noise.replace(line, "")
                when {
                    cjk.containsMatchIn(text) -> chinese++
                    word.findAll(text).count() >= 5 -> english++
                }
            }
        }
        val total = chinese + english
        return total > 0 && chinese * 10 >= total * 3 && english * 10 >= total * 3
    }
}

/**
 * Fails when the R8 mapping shows a renamed name the app relies on being stable: JNI entry
 * points (the native side binds Java_<class>_<method>, so both the class and the method name
 * must survive), the JCA provider classes Ed25519Provider registers, and termlib's libvterm
 * JNI class. Kept names never appear as a rename source in a mapping file; each expected class
 * may still appear with an identical target when only some members were renamed.
 */
abstract class CheckMinifiedMappingTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mappings: ConfigurableFileCollection

    /** Class name to the member names that must not be renamed; an empty set checks the class only. */
    private val requiredNames = mapOf(
        // libztpty.so binds Java_dev_zerotermux_terminal_data_PtyProcess_<method>.
        "dev.zerotermux.terminal.data.PtyProcess" to setOf(
            "nativeSpawn", "nativeWaitPid", "nativeKill", "nativeSetWindowSize", "nativeClose",
        ),
        // libztpty.so binds Java_dev_zerotermux_environment_data_AndroidGroups_<method>.
        "dev.zerotermux.environment.data.AndroidGroups" to setOf(
            "nativeUserName", "nativeGroups",
        ),
        // ids.c FindClass'es this to build the array nativeGroups returns.
        "dev.zerotermux.runtime.data.GuestGroup" to emptySet(),
        // termlib's libvterm binds Java_org_connectbot_terminal_TerminalNative_<method>.
        "org.connectbot.terminal.TerminalNative" to setOf(
            "nativeInit", "nativeDestroy", "nativeWriteInputBuffer", "nativeWriteInputArray",
            "nativeResize", "nativeDispatchKey", "nativeDispatchCharacter", "nativePaste",
            "nativeGetCells", "nativeSetPaletteColors", "nativeSetDefaultColors",
            "nativeSetBoldHighbright", "nativeDispatchMouseMove", "nativeDispatchMouseButton",
        ),
        // The JCA instantiates these through the class names Ed25519Provider registers.
        "dev.zerotermux.ssh.data.Ed25519PublicKeyFactory" to emptySet(),
        "dev.zerotermux.ssh.data.Ed25519VerifySignature" to emptySet(),
        // sshlib's Ed25519Provider builds the JCA service class names from java.`package`.name
        // at run time, so these classes must keep both their names and their package.
        "org.connectbot.sshlib.crypto.ed25519.Ed25519Provider" to emptySet(),
        "org.connectbot.sshlib.crypto.ed25519.Ed25519KeyFactory" to emptySet(),
        "org.connectbot.sshlib.crypto.ed25519.Ed25519KeyPairGenerator" to emptySet(),
        // JobScheduler instantiates manifest-declared services by class name; AGP keeps
        // them, and this entry proves R8 did not rename PluginTaskJobService anyway.
        "dev.zerotermux.plugins.data.PluginTaskJobService" to emptySet(),
    )

    @TaskAction
    fun run() {
        val problems = mutableListOf<String>()
        mappings.files.sortedBy { it.path }.forEach { mapping ->
            if (!mapping.isFile) {
                problems += "${mapping.path}: mapping file missing (was the variant built with R8?)"
            } else {
                checkMapping(mapping, problems)
            }
        }
        if (problems.isEmpty()) {
            logger.lifecycle("checkMinifiedMapping: all required names kept")
        } else {
            throw GradleException(
                "R8 renamed names the app needs stable:\n" + problems.joinToString("\n") { "  $it" }
            )
        }
    }

    private fun checkMapping(file: File, problems: MutableList<String>) {
        var section = ""
        file.forEachLine { line ->
            if (line.isBlank() || line.trimStart().startsWith("#")) return@forEachLine
            if (line[0] == ' ' || line[0] == '\t') {
                checkMember(file, section, line, problems)
                return@forEachLine
            }
            // Class header: "original.name -> obfuscated.name:".
            val arrow = line.indexOf(" -> ")
            if (arrow <= 0 || !line.endsWith(":")) return@forEachLine
            val original = line.substring(0, arrow)
            val obfuscated = line.substring(arrow + 4, line.length - 1)
            section = original
            if (original in requiredNames && obfuscated != original) {
                problems += "${file.name}: class $original renamed to $obfuscated"
            }
        }
    }

    private fun checkMember(file: File, section: String, line: String, problems: MutableList<String>) {
        val required = requiredNames[section] ?: return
        val arrow = line.indexOf(" -> ")
        if (arrow <= 0) return
        val source = line.substring(0, arrow).trim()
        val obfuscated = line.substring(arrow + 4).trim()
        val name = source.substringBefore("(").substringAfterLast(" ")
        if (name in required && obfuscated != name) {
            problems += "${file.name}: $section.$name renamed to $obfuscated"
        }
    }
}

/**
 * Writes the per-language string tables that `common/internal/LocaleStrings` falls back to:
 * one `locale/<language>.json` under the generated assets directory for each shipped language,
 * merged over the English base so a table answers every resource name on its own. The inputs
 * are the same `strings.xml` files under each `values*` resource directory the app ships —
 * the tables are derived assets and are never edited by hand.
 */
abstract class GenerateLocaleStringsTask : DefaultTask() {

    /** The `res` directory; `<qualifier>/strings.xml` under it provides the strings. */
    @get:Internal
    abstract val resDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stringFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val res = resDir.get().asFile
        val out = outputDir.get().asFile
        out.deleteRecursively()

        // Resource directory -> generated table language. Indonesian lives in values-in but
        // its table is id.json, matching the language tag LocaleStrings resolves.
        val tables = linkedMapOf(
            "values" to "en",
            "values-zh" to "zh",
            "values-fr" to "fr",
            "values-in" to "id",
            "values-ja" to "ja",
            "values-ko" to "ko",
        )
        val (baseStrings, basePlurals) = readStringResources(File(res, "values/strings.xml"), "values")
        tables.forEach { (dir, language) ->
            val (strings, plurals) = if (dir == "values") {
                baseStrings to basePlurals
            } else {
                val file = File(res, "$dir/strings.xml")
                val (localizedStrings, localizedPlurals) = readStringResources(file, dir)
                // Each table stands alone: the language's entries override the English base
                // per name (and per plural quantity), so a lookup never needs a second file.
                (baseStrings + localizedStrings) to mergePlurals(basePlurals, localizedPlurals)
            }
            val target = File(out, "locale/$language.json")
            target.parentFile.mkdirs()
            target.writeText(renderLocaleTable(strings, plurals), Charsets.UTF_8)
        }
    }

    private fun readStringResources(
        file: File,
        dir: String,
    ): Pair<Map<String, String>, Map<String, Map<String, String>>> {
        if (!file.isFile) {
            throw GradleException("generateLocaleStrings: $dir/strings.xml is missing")
        }
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val strings = linkedMapOf<String, String>()
        val plurals = linkedMapOf<String, Map<String, String>>()
        val children = document.documentElement.childNodes
        for (index in 0 until children.length) {
            val node = children.item(index)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val element = node as Element
            val name = element.getAttribute("name")
            when (element.tagName) {
                "string" -> if (name.isNotEmpty()) {
                    strings[name] = unescapeAndroidResource(element.textContent)
                }
                "plurals" -> {
                    val items = linkedMapOf<String, String>()
                    val itemNodes = element.childNodes
                    for (itemIndex in 0 until itemNodes.length) {
                        val itemNode = itemNodes.item(itemIndex)
                        if (itemNode.nodeType != Node.ELEMENT_NODE) continue
                        val item = itemNode as Element
                        if (item.tagName != "item") continue
                        val quantity = item.getAttribute("quantity")
                        if (quantity.isNotEmpty()) {
                            items[quantity] = unescapeAndroidResource(item.textContent)
                        }
                    }
                    if (name.isNotEmpty() && items.isNotEmpty()) plurals[name] = items
                }
            }
        }
        return strings to plurals
    }

    private fun mergePlurals(
        base: Map<String, Map<String, String>>,
        localized: Map<String, Map<String, String>>,
    ): Map<String, Map<String, String>> {
        val merged = base.mapValues { (_, items) -> items.toMutableMap() }.toMutableMap()
        localized.forEach { (name, items) ->
            merged.getOrPut(name) { linkedMapOf() }.putAll(items)
        }
        return merged
    }

    /**
     * Android's string cooking, the same rules tools/remote-web/export_i18n.py's
     * unescape_android applies: surrounding quotes keep inner whitespace while unquoted text
     * is trimmed, and the backslash escapes \' \" \\ \n \t \r \@ \? \uXXXX resolve. `%`
     * specifiers are left alone — they are format templates resolved at lookup time.
     */
    private fun unescapeAndroidResource(raw: String): String {
        var text = raw
        if (text.length >= 2 && text.first() == '"' && text.last() == '"') {
            text = text.substring(1, text.length - 1)
        } else {
            text = text.trim()
        }
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\' || i + 1 >= text.length) {
                out.append(c)
                i++
                continue
            }
            when (val escaped = text[i + 1]) {
                'n' -> {
                    out.append('\n')
                    i += 2
                }
                't' -> {
                    out.append('\t')
                    i += 2
                }
                'r' -> {
                    out.append('\r')
                    i += 2
                }
                '\'', '"', '\\', '@', '?' -> {
                    out.append(escaped)
                    i += 2
                }
                'u' -> {
                    val digits = text.substring(i + 2, minOf(i + 6, text.length))
                    if (digits.length == 4 && digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                        out.append(digits.toInt(16).toChar())
                        i += 6
                    } else {
                        out.append(c)
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun renderLocaleTable(
        strings: Map<String, String>,
        plurals: Map<String, Map<String, String>>,
    ): String = buildString {
        append("{\"strings\":{")
        strings.toSortedMap().entries.joinTo(this, ",") { (name, text) ->
            "${jsonQuote(name)}:${jsonQuote(text)}"
        }
        append("},\"plurals\":{")
        plurals.toSortedMap().entries.joinTo(this, ",") { (name, items) ->
            val quantities = items.toSortedMap().entries.joinToString(",") { (quantity, text) ->
                "${jsonQuote(quantity)}:${jsonQuote(text)}"
            }
            "${jsonQuote(name)}:{$quantities}"
        }
        append("}}\n")
    }

    /** Minimal JSON string quoting: quotes, backslash and control characters escaped, the rest raw UTF-8. */
    private fun jsonQuote(value: String): String = buildString(value.length + 8) {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (char < ' ') append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }
}

val repositoryRootDir = rootDir

// The checker is a unit-test-source class so it stays out of the APK and is unit
// tested; the task runs its main on the unit-test classpath, like checkNativeAlignment.
val checkArchitecture = tasks.register<JavaExec>("checkArchitecture") {
    group = "verification"
    description = "Checks the package and resource rules listed in doc/ARCHITECTURE.md"
    dependsOn("compileDebugUnitTestKotlin")
    classpath = project.tasks.named<Test>("testDebugUnitTest").get().classpath
    mainClass.set("dev.zerotermux.verify.ArchitectureCheckKt")
    args(repositoryRootDir.absolutePath)
}

val docsTree = fileTree(rootDir) {
    // Public documents live at the top level and under doc/; README.md is one bilingual file.
    include("*.md", "doc/**/*.md")
    // AGENTS.md is written for AI tools and kept in Chinese only (doc/design.md, Text and languages).
    exclude("AGENTS.md")
}

val checkDocs = tasks.register<CheckDocsTask>("checkDocs") {
    group = "verification"
    description = "Checks that every document has both Chinese and English versions"
    documents.from(docsTree)
    repositoryRoot.set(repositoryRootDir)
}

val checkMinifiedMapping = tasks.register<CheckMinifiedMappingTask>("checkMinifiedMapping") {
    group = "verification"
    description = "Checks that R8 kept the class and member names JNI and JCA lookups rely on"
    // merge<Variant>ComposeMapping is the task that writes outputs/mapping/<variant>/mapping.txt.
    dependsOn("mergeReleaseComposeMapping")
    mappings.from(
        file("build/outputs/mapping/release/mapping.txt"),
    )
}

val runtimeJniLibsDir = File(projectDir, "src/main/jniLibs")
// tools/upstream.py prepare generates all of them, arm64-v8a only.
val runtimeLibPaths = listOf(
    "libproot.so", "libproot_loader.so", "libtalloc.so", "libandroid-shmem.so",
    "libruri.so", "libchrootng.so", "libjni_cb_term.so", "libztjs.so", "libztroot.so",
).map { "arm64-v8a/$it" }

/** Repo-relative outputs declared by release-asset registries; empty while none declare any. */
val bundledAssetPaths = File(rootDir, "upstream").listFiles { file -> file.extension == "json" }
    ?.mapNotNull { file ->
        val registry = groovy.json.JsonSlurper().parse(file) as? Map<*, *> ?: return@mapNotNull null
        if (registry["kind"] != "release-asset") return@mapNotNull null
        (registry["outputs"] as? List<*>)?.filterIsInstance<String>().orEmpty()
    }
    ?.flatten()
    .orEmpty()

val checkRuntimeLibs = tasks.register("checkRuntimeLibs") {
    group = "verification"
    description = "Checks that the runtime libraries and bundled assets have been generated"
    doLast {
        val missingRuntime = runtimeLibPaths.filterNot { File(runtimeJniLibsDir, it).isFile }
        val missingAssets = bundledAssetPaths.filterNot { File(rootDir, it).isFile }
        // The Termux bootstrap archive downloads at install time instead of shipping in
        // the APK; a zip left over from an older prepare would still be packaged, so its
        // generated directory must stay empty.
        val staleBootstrap = File(rootDir, "app/src/main/assets/upstream/termux-bootstrap")
            .listFiles { file -> file.extension == "zip" }
            .orEmpty()
        if (missingRuntime.isNotEmpty() || missingAssets.isNotEmpty() || staleBootstrap.isNotEmpty()) {
            throw GradleException(
                buildString {
                    if (missingRuntime.isNotEmpty()) {
                        append("Missing runtime libraries in app/src/main/jniLibs: ")
                        append(missingRuntime.joinToString())
                        append(". ")
                    }
                    if (missingAssets.isNotEmpty()) {
                        append("Missing bundled assets: ")
                        append(missingAssets.joinToString())
                        append(". ")
                    }
                    if (staleBootstrap.isNotEmpty()) {
                        append("Stale bundled bootstrap archives: ")
                        append(staleBootstrap.joinToString { it.name })
                        append(". Delete app/src/main/assets/upstream/termux-bootstrap/ — the bootstrap downloads at install time. ")
                    }
                    append("Run `python3 tools/upstream.py prepare` first (chroot-ng also needs the Android NDK).")
                }
            )
        }
    }
}

// The built APK is the source of truth for which .so files ship: jniLibs and the
// CMake output are all inside it. assembleDebug also runs externalNativeBuild, so
// .cxx is covered without scanning the build tree directly.
val debugApk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")

val checkNativeAlignment = tasks.register<JavaExec>("checkNativeAlignment") {
    group = "verification"
    description = "Checks that every .so packaged in the debug APK aligns its LOAD segments to 16 KB"
    // The checker is a unit-test-source class so it stays out of the APK and runs
    // on the unit-test classpath.
    dependsOn("assembleDebug", "compileDebugUnitTestKotlin")
    classpath = project.tasks.named<Test>("testDebugUnitTest").get().classpath
    mainClass.set("dev.zerotermux.runtime.NativeLibAlignmentKt")
    args(debugApk.get().asFile.absolutePath)
    inputs.file(debugApk).withPropertyName("packagedApk")
}

// licenses.json must cover every third-party module an APK can ship, transitives
// included. The resolved runtime classpath of each build type is the honest source:
// api/implementation and future configurations all land there, while dependencies
// that never ship (unit tests, androidTest, compileOnly) stay out.
val runtimeClasspathNames = android.buildTypes.map { "${it.name}RuntimeClasspath" }
val dependencyConfigurations = configurations
val shippedDependenciesFile = layout.buildDirectory.file("generated/shipped-dependencies.txt")

val generateShippedDependencies = tasks.register("generateShippedDependencies") {
    group = "verification"
    description = "Writes the group:artifact coordinates resolved on every build type's runtime classpath"
    outputs.file(shippedDependenciesFile)
    // Resolution inputs are not files, so without this the task would stay
    // up-to-date after a dependency change and the test would read stale data.
    outputs.upToDateWhen { false }
    doLast {
        val coordinates = runtimeClasspathNames
            .flatMap { dependencyConfigurations.getByName(it).incoming.resolutionResult.allDependencies }
            .filterIsInstance<ResolvedDependencyResult>()
            .mapNotNull { it.selected.id as? ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}" }
            .toSortedSet()
        shippedDependenciesFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(coordinates.joinToString("\n", postfix = "\n"))
        }
    }
}

val licenseAssets = fileTree("src/main/assets") {
    include("licenses.json", "licenses/**")
}

// LicenseManifestTest reads the generated list and the manifest through plain file
// paths, so neither is a test input by default; declare both or edits would not
// re-run the tests.
tasks.withType<Test>().configureEach {
    dependsOn(generateShippedDependencies)
    inputs.files(shippedDependenciesFile, licenseAssets)
    // TerminalPromptFontTest reads the bundled TTF directly, outside the test classpath.
    inputs.file("src/main/res/font/jetbrains_mono_nerd_font_mono_regular.ttf")
    // The whole suite takes ~3.6 min (1993 tests) on an idle Linux CI runner, but 11 min
    // 50 s on a 6-vCPU runner kept saturated by eight busy processes, and a run on a loaded
    // runner was killed at the old 12-minute limit: the test worker then exited with code 1
    // and no failed test name. 20 minutes leaves that case room and still ends a hung test
    // (on 2026-12-14 one waited 3h18m on a child process and blocked every queued CI run).
    timeout = Duration.ofMinutes(20)
    // RegionContractDocumentsTest rewrites doc/schema/regions from the code when asked.
    System.getProperty("zt.exportRegions")?.let { systemProperty("zt.exportRegions", it) }
    // Parity tests load termlib's host build, which tools/upstream.py prepare writes here.
    // It is a plain folder path, not a task input, so a rebuilt library is picked up on the
    // next run only if the test classes rerun; prepare changes the sources the tests read.
    val termlibHost = layout.buildDirectory.dir("termlib-host").get().asFile.absolutePath
    systemProperty("zt.termlibHostDir", termlibHost)
    systemProperty("java.library.path", termlibHost)
}

abstract class GenerateUpstreamAssetsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val registry: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val disclaimers: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val root = outputDir.get().asFile
        root.deleteRecursively()
        registry.get().asFile.copyTo(root.resolve("upstream/${registry.get().asFile.name}"))
        disclaimers.forEach { it.copyTo(root.resolve("disclaimer/${it.name}")) }
    }
}

// Registered as a generated asset directory so every task reading assets, lint included,
// depends on the copy. The disclaimer is read from the repository's own DISCLAIMER files so
// the text in the app and the text on GitHub cannot drift apart.
val generateUpstreamAssets = tasks.register<GenerateUpstreamAssetsTask>("generateUpstreamAssets") {
    description = "Copies the upstream registry and the disclaimer the app reads into generated assets"
    registry.set(rootProject.layout.projectDirectory.file("upstream/termux-bootstrap.json"))
    disclaimers.from(
        rootProject.layout.projectDirectory.file("DISCLAIMER.md"),
        rootProject.layout.projectDirectory.file("DISCLAIMER.en.md"),
    )
}

val generateLocaleStrings = tasks.register<GenerateLocaleStringsTask>("generateLocaleStrings") {
    description = "Generates the per-language string tables assets/locale/ that LocaleStrings reads"
    resDir.set(file("src/main/res"))
    stringFiles.from(
        fileTree("src/main/res") { include("values*/strings.xml") },
    )
    outputDir.set(layout.buildDirectory.dir("generated/locale-strings"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateUpstreamAssets,
            GenerateUpstreamAssetsTask::outputDir,
        )
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateLocaleStrings,
            GenerateLocaleStringsTask::outputDir,
        )
    }
}

tasks.named("preBuild") {
    dependsOn(checkRuntimeLibs)
}

tasks.named("check") {
    dependsOn(checkArchitecture, checkDocs, checkNativeAlignment, checkMinifiedMapping)
}
