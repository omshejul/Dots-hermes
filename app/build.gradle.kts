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
    implementation("io.coil-kt:coil-compose:2.7.0")
    val commonmark = "0.33.0"
    implementation("org.commonmark:commonmark:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmark")
    implementation("org.commonmark:commonmark-ext-task-list-items:$commonmark")
    implementation("dev.snipme:highlights:1.0.0")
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
