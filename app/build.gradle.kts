import app.dotshermes.PortraitGradient
import java.awt.Color
import javax.imageio.ImageIO
import kotlin.math.roundToInt

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Firebase (notifications push, statistiques d'usage) : appliqué seulement si app/google-services.json est présent,
    // pour que le dépôt se construise tel quel (CI, contributeurs) — le push et les statistiques sont alors désactivés.
    alias(libs.plugins.google.services) apply false
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

/** Variable d'environnement (CI) ou propriété Gradle (-P / gradle.properties), sinon [default]. */
fun setting(env: String, property: String, default: String): String =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: (project.findProperty(property) as String?)?.takeIf { it.isNotBlank() }
        ?: default

android {
    namespace = "app.dotshermes"
    compileSdk = 36

    defaultConfig {
        val mapsKey = setting("MENAKA_MAPS_KEY", "menakaMapsKey", "")
            .ifBlank { file("${System.getProperty("user.home")}/.config/dots-android/maps-key").takeIf { it.isFile }?.readText()?.trim().orEmpty() }
        manifestPlaceholders["mapsKey"] = mapsKey
        buildConfigField("boolean", "MAPS_CONFIGURED", mapsKey.isNotEmpty().toString())
        applicationId = "com.omshejul.dots"
        minSdk = 26
        targetSdk = 36
        // La CI fournit un numéro croissant et un nom de version suffixé par le numéro de build.
        versionCode = setting("VERSION_CODE", "appVersionCode", "2").toInt()
        versionName = setting("VERSION_NAME", "appVersionName", "0.2.0")
        // Adresse proposée sur l'écran d'appairage ; vide par défaut (chacun saisit la sienne).
        val invite = System.getenv("MENAKA_INVITE").orEmpty()
        require(invite.isEmpty() || invite.matches(Regex("[0-9a-f]{64}")))
        buildConfigField("String", "PHONE_INVITE", "\"$invite\"")
        buildConfigField("String", "DEFAULT_GATEWAY_URL", "\"${setting("DEFAULT_GATEWAY_URL", "defaultGatewayUrl", "wss://menaka.theom.app/dots/ws")}\"")
        // Dépôt GitHub dont les releases mettent l'app à jour (« owner/repo ») ; vide = pas de mise à jour
        // intégrée. La CI y met le dépôt qui publie : un fork ne propose donc que ses propres releases.
        buildConfigField("String", "UPDATE_REPO", "\"${setting("UPDATE_REPO", "updateRepo", "")}\"")
    }

    signingConfigs {
        // Clé de publication fournie par la CI (secrets) ou en local via les mêmes variables.
        val keystore = System.getenv("SIGNING_KEYSTORE")
        if (keystore != null && file(keystore).exists()) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sans clé de publication, l'APK est signé avec la clé de debug : installable, mais une
            // mise à jour vers une version signée « pour de vrai » demandera de désinstaller d'abord.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation("androidx.core:core-remoteviews:1.1.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.google.maps.android:maps-compose:6.4.1")
    implementation("com.google.android.libraries.places:places:5.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.process)
    // Firebase tire une vieille version de fragment (< 1.3) ; celle-ci gère correctement les demandes de permission.
    implementation(libs.androidx.fragment)
    implementation(libs.okhttp)
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    val commonmark = "0.33.0"
    implementation("org.commonmark:commonmark:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmark")
    implementation("org.commonmark:commonmark-ext-task-list-items:$commonmark")
    implementation("dev.snipme:highlights:1.0.0")
    implementation("org.apache.commons:commons-csv:1.10.0")
    implementation("ru.noties:jlatexmath-android:0.2.0")
    implementation(libs.androidx.work.runtime)
    implementation("androidx.room:room-runtime:2.6.1")
    annotationProcessor("androidx.room:room-compiler:2.6.1")
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    // Statistiques d'usage (Google Analytics) : inactives, comme le push, sans google-services.json.
    implementation(libs.firebase.analytics)
    // Appairage de l'app web : lecture du QR code du navigateur (modèle ML Kit embarqué, sans Play Services).
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.mlkit.barcode.scanning)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies {
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}

// Render the approved Bold avatar treatment from the original portrait.
// CSS filter order: saturate(1.85) contrast(1.39) brightness(.93).
abstract class RenderLauncher : DefaultTask() {
    @get:InputFile abstract val portrait: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun render() {
        val image = ImageIO.read(portrait.get().asFile)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val pixel = image.getRGB(x, y)
            val red = pixel shr 16 and 255
            val green = pixel shr 8 and 255
            val blue = pixel and 255
            val luma = .213 * red + .715 * green + .072 * blue
            fun channel(value: Int): Int {
                val saturated = luma + (value - luma) * 1.85
                return (((saturated - 127.5) * 1.39 + 127.5) * .93).roundToInt().coerceIn(0, 255)
            }
            image.setRGB(x, y, (pixel and -0x1000000) or (channel(red) shl 16) or
                (channel(green) shl 8) or channel(blue))
        }
        val file = output.file("drawable-nodpi/menaka.png").get().asFile
        file.parentFile.mkdirs()
        ImageIO.write(image, "png", file)
    }
}
val renderLauncher = tasks.register<RenderLauncher>("renderLauncher") {
    portrait.set(layout.projectDirectory.file("art/menaka.png"))
    output.set(layout.buildDirectory.dir("generated/launcher/res"))
}
androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(renderLauncher, RenderLauncher::output)
}

// Android launchers can only display icons declared in the installed manifest.
// Sample the RGB cube plus neutral and saturated midpoints. Share each transparent hairstyle across every shade.
abstract class LauncherShades : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val hair: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val foreground: RegularFileProperty
    @get:OutputDirectory abstract val res: DirectoryProperty
    @get:OutputDirectory abstract val code: DirectoryProperty
    @get:OutputFile abstract val manifest: RegularFileProperty

    @TaskAction fun generate() {
        val shades = sortedSetOf<Int>()
        val levels = 0..255 step 51
        for (r in levels) for (g in levels) for (b in levels) shades += (r shl 16) or (g shl 8) or b
        for (grey in 26..255 step 51) shades += grey * 0x010101
        for (angle in 0 until 360 step 15) shades.add(Color.HSBtoRGB(angle / 360f, 1f, 1f) and 0xffffff)
        val root = res.get().asFile
        root.deleteRecursively()
        fun write(file: File, content: String) {
            file.parentFile.mkdirs()
            file.writeText(content.trimIndent())
        }
        val ns = """xmlns:android="http://schemas.android.com/apk/res/android""""
        val aliases = StringBuilder()
        val themes = StringBuilder()
        val index = StringBuilder()
        fun alias(name: String) {
            aliases.appendLine("""
                <activity-alias android:name=".Launcher_$name" android:targetActivity=".MainActivity"
                    android:enabled="false" android:exported="true" android:icon="@mipmap/$name">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN"/>
                        <category android:name="android.intent.category.LAUNCHER"/>
                    </intent-filter>
                </activity-alias>""")
        }
        // Keep all original component names valid across updates, even when disabled.
        val backgrounds = listOf("sky", "bubblegum", "tangerine", "grape", "lime", "sun")
            .associateWith { "@drawable/gradient_$it" }.toMutableMap()
        for (rgb in shades) {
            val hex = "%06X".format(rgb)
            val name = "rgb_" + hex.lowercase()
            val (top, middle, bottom) = PortraitGradient.colors(rgb).map { "#%06X".format(it and 0xffffff) }
            val gradient = """<gradient android:angle="270" android:startColor="$top"
                android:centerColor="$middle" android:endColor="$bottom"/>"""
            backgrounds[name] = "@drawable/gradient_$name"
            write(root.resolve("drawable/gradient_$name.xml"), "<shape $ns>$gradient</shape>")
            write(root.resolve("mipmap-anydpi-v26/$name.xml"), """
                <adaptive-icon $ns>
                    <background android:drawable="@drawable/gradient_$name"/>
                    <foreground android:drawable="@drawable/ic_launcher_foreground"/>
                    <monochrome android:drawable="@drawable/ic_stat_hermes"/>
                </adaptive-icon>
            """)
            write(root.resolve("drawable-v31/launch_$name.xml"), """
                <layer-list $ns>
                    <item><inset android:inset="16.67%"><shape android:shape="oval">$gradient</shape></inset></item>
                    <item android:drawable="@drawable/ic_launcher_foreground"/>
                </layer-list>
            """)
            alias(name)
            themes.appendLine("""
                <style name="Launch$hex" parent="LaunchSky">
                    <item name="android:windowSplashScreenAnimatedIcon">@drawable/launch_$name</item>
                </style>""")
            index.appendLine("    \"#$hex\" to R.style.Launch$hex,")
        }
        val inset = foreground.get().asFile.readText()
        for (file in hair.get().asFile.listFiles()!!.filter { it.extension == "png" }.sorted()) {
            val layer = file.nameWithoutExtension
            val style = layer.removePrefix("hair_")
            file.copyTo(root.resolve("drawable-nodpi/$layer.png").apply { parentFile.mkdirs() })
            write(root.resolve("drawable/portrait_$style.xml"), inset.replace("@drawable/menaka", "@drawable/$layer"))
            for ((shade, background) in backgrounds) {
                val name = "${shade}_$style"
                write(root.resolve("mipmap-anydpi-v26/$name.xml"), """
                    <adaptive-icon $ns>
                        <background android:drawable="$background"/>
                        <foreground android:drawable="@drawable/portrait_$style"/>
                        <monochrome android:drawable="@drawable/portrait_$style"/>
                    </adaptive-icon>
                """)
                alias(name)
            }
        }
        write(root.resolve("values-v31/shades.xml"), "<resources>$themes</resources>")
        write(code.file("LauncherShades.kt").get().asFile,
            "package app.dotshermes\n\ninternal val launcherShades = mapOf(\n$index)\n")
        // The target activity must precede every alias in the merged manifest.
        write(manifest.get().asFile, """
            <manifest $ns><application>
                <activity android:name=".MainActivity"/>
                $aliases
            </application></manifest>
        """)
    }
}

val launcherShades = tasks.register<LauncherShades>("launcherShades") {
    hair.set(layout.projectDirectory.dir("art/launcher-hair"))
    foreground.set(layout.projectDirectory.file("src/main/res/drawable/ic_launcher_foreground.xml"))
    res.set(layout.buildDirectory.dir("generated/shades/res"))
    code.set(layout.buildDirectory.dir("generated/shades/kotlin"))
    manifest.set(layout.buildDirectory.file("generated/shades/AndroidManifest.xml"))
}
androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(launcherShades, LauncherShades::res)
    variant.sources.kotlin?.addGeneratedSourceDirectory(launcherShades, LauncherShades::code)
    variant.sources.manifests.addGeneratedManifestFile(launcherShades, LauncherShades::manifest)
}
