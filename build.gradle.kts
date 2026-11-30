import com.android.build.api.dsl.ApplicationExtension
import java.util.Properties

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    // Not applied anywhere (AGP 9 has built-in Kotlin); only pins the Kotlin version
    // so it matches the Compose compiler plugin.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.compose.compiler) apply false
}

// The app's own release key: root chumpy.keystore + keystore.properties (both gitignored),
// one key for both build types — a release still installs right over a debug install and
// keeps its data, but the signature is a real identity now, not the machine's debug
// certificate that Play Protect flags. A checkout without the pair falls back to the
// debug key, the old way.
// every apk module signs the same way so official plugins share chumpy's certificate
subprojects {
    plugins.withId("com.android.application") {
        extensions.configure<ApplicationExtension> {
            val keystoreProps = rootProject.file("keystore.properties")
            if (keystoreProps.isFile) {
                val props = Properties().apply { keystoreProps.inputStream().use { load(it) } }
                signingConfigs.create("release") {
                    storeFile = rootProject.file(props.getProperty("storeFile"))
                    storePassword = props.getProperty("storePassword")
                    keyAlias = props.getProperty("keyAlias")
                    keyPassword = props.getProperty("keyPassword")
                    // minSdk 26: v2 is what every device reads; v3 carries the same key for the
                    // newer verifiers. v1 (JAR signing) serves nothing below 24.
                    enableV1Signing = false
                    enableV2Signing = true
                    enableV3Signing = true
                }
            }
            val signing = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            buildTypes.getByName("release").signingConfig = signing
            buildTypes.getByName("debug").signingConfig = signing
        }
    }
}
