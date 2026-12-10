import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * Orca's GLSL 1.40 shaders (resources/shaders/140), turned into GLSL ES 3.00 as resources/shaders/ES, where Orca's
 * GLShadersManager looks for them when built with SLIC3R_OPENGL_ES (Orca ships no ES set): the version line becomes
 * "300 es" with default precisions (samplers too: a lowp default would read the shadow and SSAO depth maps coarsely), and the desktop-only GL_ARB extensions go (their #ifdef fallbacks stay).
 * shortcut: shaders with a geometry stage (dashed_thick_lines) cannot run on ES and are left out.
 */
abstract class OrcaShaders : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val shaders: DirectoryProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun convert() {
        val out = output.get().asFile.also { it.deleteRecursively(); it.mkdirs() }
        val all = shaders.get().asFile.listFiles()!!
        val geometry = all.filter { it.extension == "gs" }.map { it.nameWithoutExtension }.toSet()
        all.filter { (it.extension == "vs" || it.extension == "fs") && it.nameWithoutExtension !in geometry }.forEach { f ->
            val es = f.readLines().filterNot { it.startsWith("#extension GL_ARB") }.joinToString("\n") {
                if (it.startsWith("#version")) "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;" else it
            }
            out.resolve(f.name).writeText(es + "\n")
        }
    }
}

val orcaShaders = tasks.register<OrcaShaders>("orcaShaders") {
    shaders.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/shaders/140"))
    output.set(layout.buildDirectory.dir("generated/orcaShaders"))
}

/**
 * Orca's settings layout and Preview menus, read from its sources by tools/extract_tabs.py into assets/tabs.json on every
 * build: an Orca upgrade brings its new settings, groups, icons and colour schemes without editing the app.
 */
abstract class OrcaLayout : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val script: RegularFileProperty
    /** The Orca files the script reads (for up-to-date checks); it is given their checkout root. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Internal abstract val orca: DirectoryProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:javax.inject.Inject abstract val exec: org.gradle.process.ExecOperations

    @TaskAction fun extract() {
        val out = output.get().asFile.also { it.deleteRecursively(); it.mkdirs() }
        exec.exec { commandLine("python3", script.get().asFile.path, orca.get().asFile.path, out.resolve("tabs.json").path) }
    }
}

/** Packs Orca's printer/filament/process profiles (JSON and the plate textures, no other images), its calibration and handy models into assets/profiles.zip. */
abstract class ProfilesZip : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val profiles: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val calib: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val handyModels: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val images: DirectoryProperty
    /** resources/web/homepage/img: the Home page's New Project and Open Project pictures (i4.png, i5.png). */
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val homeImages: DirectoryProperty
    /** tools/extract_tabs.py's output: the settings page and group icons it names are bundled too. */
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tabs: RegularFileProperty
    /** The app's Kotlin sources: every quoted name there that is an Orca icon gets bundled (no list to keep up). */
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val code: DirectoryProperty
    /** OrcaShaders' output, packed as shaders/ES. */
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val shaders: DirectoryProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun pack() {
        val root = profiles.get().asFile
        val out = output.get().asFile.also { it.deleteRecursively(); it.mkdirs() }
        ZipOutputStream(out.resolve("profiles.zip").outputStream().buffered()).use { zip ->
            // The JSON, and the files the printer models name: the plate texture ("bed_texture") and the bed model under
            // the plate ("bed_model"), drawn as Orca does.
            val textureRef = Regex("\"bed_(?:texture|model)\"\\s*:\\s*\"([^\"]+)\"")
            val textures = root.listFiles()!!.filter { it.isDirectory }.flatMap { vendor ->
                vendor.walkTopDown().filter { it.isFile && it.extension == "json" }
                    .flatMap { j -> textureRef.findAll(j.readText()).map { vendor.resolve(it.groupValues[1]) } }
            }.filter { it.isFile }.toSet()
            (root.walkTopDown().filter { it.isFile && it.extension == "json" } + textures).sorted().forEach { f ->
                zip.putNextEntry(ZipEntry("profiles/" + f.relativeTo(root).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            // resources/calib: the models Orca's calibration menu loads (its .py generator script is not needed).
            val calibRoot = calib.get().asFile
            calibRoot.walkTopDown().filter { it.isFile && it.extension != "py" }.sorted().forEach { f ->
                zip.putNextEntry(ZipEntry("calib/" + f.relativeTo(calibRoot).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            shaders.get().asFile.listFiles()!!.sorted().forEach { f ->
                zip.putNextEntry(ZipEntry("shaders/ES/" + f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            // resources/handy_models: the "Add Handy models" menu's files.
            handyModels.get().asFile.listFiles()!!.filter { it.isFile }.sorted().forEach { f ->
                zip.putNextEntry(ZipEntry("handy_models/" + f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        // Orca's icons, as plain assets (drawn by SvgIcons): those the app's code names, as "toolbar_move" or "cog".
        val img = images.get().asFile
        // A template like "menu_mirror_${axis}" takes every icon starting with its fixed part.
        val quoted = Regex("\"([A-Za-z0-9_-]+)(\"|\\$\\{)")
        val svgs = img.list()!!.filter { it.endsWith(".svg") }.map { it.removeSuffix(".svg") }
        val icons = code.get().asFile.walkTopDown().filter { it.extension == "kt" }
            .flatMap { f -> quoted.findAll(f.readText()) }
            .flatMap { m -> if (m.groupValues[2] == "\"") listOf(m.groupValues[1]) else svgs.filter { it.startsWith(m.groupValues[1]) && !it.endsWith("_dark") } }
            .toList()
        out.resolve("icons").mkdirs()
        val tabIcons = Regex("\"icon\": \"([^\"]+)\"").findAll(tabs.get().asFile.readText()).map { it.groupValues[1] }
        (icons + tabIcons).distinct().map { images.get().asFile.resolve("$it.svg") }.filter { it.exists() }
            .forEach { it.copyTo(out.resolve("icons/${it.name}"), overwrite = true) }
        listOf("i4.png", "i5.png").forEach { homeImages.get().asFile.resolve(it).copyTo(out.resolve("icons/home_$it"), overwrite = true) }
        // Orca's choice icons: a setting's option "v" shows param_v.svg when it exists (Field.cpp).
        images.get().asFile.listFiles { f -> f.name.startsWith("param_") && f.name.endsWith(".svg") }!!
            .forEach { it.copyTo(out.resolve("icons/${it.name}"), overwrite = true) }
    }
}

val orcaLayout = tasks.register<OrcaLayout>("orcaLayout") {
    val orcaDir = rootProject.layout.projectDirectory.dir("native/OrcaSlicer")
    script.set(rootProject.layout.projectDirectory.file("tools/extract_tabs.py"))
    orca.set(orcaDir)
    sources.from(listOf("src/slic3r/GUI/Tab.cpp", "src/libslic3r/PublishSettings.cpp", "src/slic3r/GUI/GUI_Factories.cpp",
        "src/slic3r/GUI/GCodeViewer.cpp", "src/libvgcode/include/Types.hpp").map { orcaDir.file(it) })
    output.set(layout.buildDirectory.dir("generated/orcaLayout"))
}

val profilesZip = tasks.register<ProfilesZip>("profilesZip") {
    profiles.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/profiles"))
    calib.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/calib"))
    handyModels.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/handy_models"))
    images.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/images"))
    homeImages.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/web/homepage/img"))
    tabs.set(orcaLayout.flatMap { it.output.file("tabs.json") })
    code.set(layout.projectDirectory.dir("src/main/java"))
    shaders.set(orcaShaders.flatMap { it.output })
}

android {
    namespace = "app.orcadroid"
    // Compose BOM 2026.12 needs the 37.1 minor SDK (platforms;android-37.1).
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "app.orcadroid"
        minSdk = 26
        targetSdk = 37
        versionCode = 20
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                // Slicing at -O0 is unusably slow: build the native core optimized in every variant.
                arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release")
                // CI: compiler cache, so a push does not rebuild all of libslic3r.
                System.getenv("CCACHE")?.let { arguments += listOf("-DCMAKE_C_COMPILER_LAUNCHER=$it", "-DCMAKE_CXX_COMPILER_LAUNCHER=$it") }
                targets += "orcadroid"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "4.5.1"
        }
    }

    buildFeatures { compose = true }
    // Already deflated: stored as-is so it is not compressed twice.
    androidResources { noCompress += "zip" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(profilesZip, ProfilesZip::output)
        variant.sources.assets?.addGeneratedSourceDirectory(orcaLayout, OrcaLayout::output)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    testImplementation("junit:junit:4.13.2")
}
