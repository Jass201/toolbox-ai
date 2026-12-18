package com.toolboxai.app.builder

/** Known-good project skeleton for generated apps. Dependencies are fixed here, never chosen by the AI. */
object Templates {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "\\\"").replace("'", "\\'")

    fun base(spec: AppSpec): Map<String, String> {
        val p = spec.packageName; val path = p.replace('.', '/')
        val screens = spec.screens
        val bottomNav = spec.template == "compose-bottom-nav" && screens.size > 1
        val main = buildString {
            appendLine("package $p\n")
            appendLine("import android.os.Bundle\nimport androidx.activity.ComponentActivity\nimport androidx.activity.compose.setContent\nimport androidx.activity.enableEdgeToEdge")
            appendLine("import androidx.compose.foundation.layout.*\nimport androidx.compose.material3.*\nimport androidx.compose.runtime.*\nimport androidx.compose.ui.Modifier")
            appendLine("import androidx.compose.material.icons.Icons\nimport androidx.compose.material.icons.filled.Circle")
            appendLine("import $p.ui.*\nimport $p.ui.theme.AppTheme\n")
            appendLine("class MainActivity : ComponentActivity() {")
            appendLine("    override fun onCreate(savedInstanceState: Bundle?) {\n        super.onCreate(savedInstanceState)\n        enableEdgeToEdge()\n        setContent { AppTheme { AppScaffold() } }\n    }\n}\n")
            appendLine("@OptIn(ExperimentalMaterial3Api::class)\n@Composable\nfun AppScaffold() {")
            appendLine("    var current by rememberSaveable { mutableIntStateOf(0) }")
            appendLine("    val titles = listOf(${screens.joinToString { "\"${esc(it.name)}\"" }})")
            appendLine("    Scaffold(")
            appendLine("        topBar = { TopAppBar(title = { Text(titles[current]) }) },")
            if (bottomNav) appendLine("        bottomBar = { NavigationBar { titles.forEachIndexed { i, t -> NavigationBarItem(selected = current == i, onClick = { current = i }, icon = { Icon(Icons.Filled.Circle, null) }, label = { Text(t) }) } } },")
            appendLine("    ) { pad ->")
            appendLine("        Box(Modifier.padding(pad).fillMaxSize()) {")
            appendLine("            when (current) {")
            screens.forEachIndexed { i, s -> appendLine("                $i -> ${s.name}Screen()") }
            appendLine("            }")
            if (!bottomNav && screens.size > 1) appendLine("            // Additional screens are reachable from the bottom navigation template; set template to compose-bottom-nav.")
            appendLine("        }\n    }\n}")
        }
        return linkedMapOf(
            "settings.gradle.kts" to """
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "${esc(spec.appName)}"
include(":app")
""".trimStart(),
            "build.gradle.kts" to """
plugins {
    id("com.android.application") version "8.10.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21" apply false
}
""".trimStart(),
            "gradle.properties" to "org.gradle.jvmargs=-Xmx3g\nandroid.useAndroidX=true\nandroid.nonTransitiveRClass=true\n",
            "gradle/wrapper/gradle-wrapper.properties" to "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.14.3-bin.zip\n",
            "app/build.gradle.kts" to """
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "$p"
    compileSdk = 36
    defaultConfig {
        applicationId = "$p"
        minSdk = 26
        targetSdk = 36
        versionCode = ${spec.versionCode}
        versionName = "${esc(spec.versionName)}"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes { release { isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlin { jvmToolchain(17) }
    buildFeatures { compose = true }
    lint { abortOnError = true; checkReleaseBuilds = true }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.00"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.06.00"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
""".trimStart(),
            "app/proguard-rules.pro" to "# Generated by TOOLBOX AI\n",
            "app/src/main/AndroidManifest.xml" to """
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
${spec.permissions.joinToString("\n") { "    <uses-permission android:name=\"$it\" />" }}
    <application android:label="@string/app_name" android:icon="@mipmap/ic_launcher" android:supportsRtl="true" android:theme="@android:style/Theme.Material.Light.NoActionBar">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
""".trimStart(),
            "app/src/main/res/values/strings.xml" to "<resources>\n    <string name=\"app_name\">${esc(spec.appName)}</string>\n</resources>\n",
            "app/src/main/res/values/colors.xml" to "<resources>\n    <color name=\"ic_bg\">#FF5B4BC4</color>\n</resources>\n",
            "app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml" to """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_bg" />
    <foreground android:drawable="@drawable/ic_fg" />
</adaptive-icon>
""",
            "app/src/main/res/drawable/ic_fg.xml" to """<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#FFFFFF" android:pathData="M54,32 L74,54 L54,76 L34,54 Z" />
</vector>
""",
            "app/src/main/java/$path/MainActivity.kt" to main,
            "app/src/main/java/$path/ui/theme/Theme.kt" to """
package $p.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= 31) { if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx) } else if (dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = scheme, content = content)
}
""".trimStart(),
            "app/src/test/java/$path/SanityTest.kt" to """
package $p

import org.junit.Assert.assertEquals
import org.junit.Test

class SanityTest { @Test fun packageIsCorrect() = assertEquals("$p", SanityTest::class.java.`package`!!.name) }
""".trimStart(),
            "app/src/androidTest/java/$path/LaunchTest.kt" to """
package $p

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import org.junit.Rule
import org.junit.Test

class LaunchTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    @Test fun firstScreenTitleIsShown() { rule.onAllNodesWithText("${esc(screens.first().name)}").onFirst().assertExists() }
}
""".trimStart(),
            "README.md" to """
# ${spec.appName}

${spec.description}

Generated by TOOLBOX AI. Screens: ${screens.joinToString { it.name }}. Permissions: ${spec.permissions.ifEmpty { listOf("none") }.joinToString()}.

Build: `./gradlew assembleDebug` (needs JDK 17 and the Android SDK, API 36). Tests: `./gradlew test`, `./gradlew connectedAndroidTest`.
The Gradle wrapper JAR is not included; run `gradle wrapper` once or build with the TOOLBOX AI build service.
""".trimStart(),
            ".gitignore" to "/build\n/app/build\n.gradle\nlocal.properties\n*.jks\n*.p12\n",
        )
    }
}
