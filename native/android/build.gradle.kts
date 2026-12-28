import com.android.ide.common.vectordrawable.Svg2Vector
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}

val manifest = JsonSlurper().parseText(
    providers.fileContents(rootProject.layout.projectDirectory.file("../frontend/package.json")).asText.get()
) as Map<*, *>

android {
    namespace = "app.canabicultarr.prototype"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.canabicultarr.prototype"
        minSdk = 26
        targetSdk = 36
        versionName = manifest["version"] as String
        versionCode = providers.gradleProperty("nativeBuildNumber").orElse("1").get().toInt()
        require(versionCode in 1..2_100_000_000) { "Invalid Android build number" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures.compose = true
    sourceSets["main"].assets.srcDir("../strings")
}

// Use the same source artwork as Apple. Convert it once at build time with the Android SDK.
abstract class GenerateWebIcons : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val catalog: RegularFileProperty
    @get:OutputDirectory abstract val resources: DirectoryProperty
    @get:OutputDirectory abstract val sources: DirectoryProperty

    @TaskAction
    fun generate() {
        val vectors = JsonSlurper().parse(catalog.get().asFile) as Map<*, *>
        val drawables = resources.get().dir("drawable").asFile.apply { deleteRecursively(); mkdirs() }
        val mapping = sources.get().file("WebIcons.kt").asFile
        mapping.parentFile.mkdirs()
        mapping.bufferedWriter().use { out ->
            out.appendLine("package app.canabicultarr.prototype")
            out.appendLine("internal fun webDrawable(name: String) = when (name) {")
            for ((key, svg) in vectors) {
                val name = key as String
                require(name.matches(Regex("[a-zA-Z0-9]+")))
                val id = "web_" + name.lowercase()
                val input = temporaryDir.resolve("$name.svg").apply { writeText(svg as String) }
                val output = drawables.resolve("$id.xml")
                val error = output.outputStream().use { Svg2Vector.parseSvgToXml(input.toPath(), it) }
                check(error.isNullOrBlank() && output.length() > 0) { "$name: $error" }
                out.appendLine("    \"$name\" -> R.drawable.$id")
            }
            out.appendLine("    else -> R.drawable.web_info")
            out.appendLine("}")
        }
    }
}

androidComponents.onVariants { variant ->
    val icons = tasks.register<GenerateWebIcons>("generate${variant.name.replaceFirstChar { it.uppercase() }}WebIcons") {
        catalog.set(rootProject.layout.projectDirectory.file("icons/web.json"))
    }
    variant.sources.res?.addGeneratedSourceDirectory(icons, GenerateWebIcons::resources)
    variant.sources.java?.addGeneratedSourceDirectory(icons, GenerateWebIcons::sources)
}

dependencies {
    implementation(project(":engine"))
    implementation("androidx.biometric:biometric:1.1.0")
    // FragmentActivity must support Compose's Activity Result permission requests.
    implementation("androidx.fragment:fragment:1.8.9")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
}
