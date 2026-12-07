import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** Packs Orca's printer/filament/process profiles (JSON only, no images) and its calibration models into assets/profiles.zip. */
abstract class ProfilesZip : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val profiles: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val calib: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val images: DirectoryProperty
    /** tools/extract_tabs.py's output: the settings page and group icons it names are bundled too. */
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tabs: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun pack() {
        val root = profiles.get().asFile
        val out = output.get().asFile.also { it.deleteRecursively(); it.mkdirs() }
        ZipOutputStream(out.resolve("profiles.zip").outputStream().buffered()).use { zip ->
            root.walkTopDown().filter { it.isFile && it.extension == "json" }.sorted().forEach { f ->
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
        }
        // Orca's toolbar icons, as plain assets (drawn by SvgIcons).
        val icons = listOf("toolbar_move", "toolbar_rotate", "toolbar_scale", "toolbar_flatten", "toolbar_cut", "toolbar_measure",
            "reduce_triangles", "toolbar_meshboolean", "toolbar_text", "svg_part", "toolbar_brimears", "toolbar_arrange",
            "toolbar_orient", "topbar_undo", "topbar_redo", "cog", "toolbar_open", "split_objects", "split_parts", "instance_add",
            "instance_remove", "menu_mirror_x", "menu_mirror_y", "menu_mirror_z", "custom-gcode_quality", "custom-gcode_time",
            "menu_filament", "custom-gcode_motion", "retraction", "custom-gcode_filament", "im_gcode_pause", "im_gcode_custom",
            "toolbar_add_plate", "align_x_center", "add_copies")
        out.resolve("icons").mkdirs()
        val tabIcons = Regex("\"icon\": \"([^\"]+)\"").findAll(tabs.get().asFile.readText()).map { it.groupValues[1] }
        (icons + tabIcons).distinct().map { images.get().asFile.resolve("$it.svg") }.filter { it.exists() }
            .forEach { it.copyTo(out.resolve("icons/${it.name}"), overwrite = true) }
        // Orca's choice icons: a setting's option "v" shows param_v.svg when it exists (Field.cpp).
        images.get().asFile.listFiles { f -> f.name.startsWith("param_") && f.name.endsWith(".svg") }!!
            .forEach { it.copyTo(out.resolve("icons/${it.name}"), overwrite = true) }
    }
}

val profilesZip = tasks.register<ProfilesZip>("profilesZip") {
    profiles.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/profiles"))
    calib.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/calib"))
    images.set(rootProject.layout.projectDirectory.dir("native/OrcaSlicer/resources/images"))
    tabs.set(layout.projectDirectory.file("src/main/assets/tabs.json"))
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
        versionCode = 1
        versionName = "0.1.0"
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
    onVariants { variant -> variant.sources.assets?.addGeneratedSourceDirectory(profilesZip, ProfilesZip::output) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
}
