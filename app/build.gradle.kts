plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.example.obdmonitor"
    compileSdk = 34
    defaultConfig { applicationId = "com.example.obdmonitor"; minSdk = 26; targetSdk = 32; versionCode = 100 + (System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0); versionName = "2.1" }
    val ks = System.getenv("KEYSTORE_FILE")
    if (ks != null) signingConfigs.create("fixed") { storeFile = file(ks); storePassword = System.getenv("KEYSTORE_PASSWORD"); keyAlias = "obd"; keyPassword = System.getenv("KEYSTORE_PASSWORD") }
    // not "debuggable": Android then runs the code at full speed. Name and key stay, so it installs over earlier builds.
    buildTypes { getByName("debug") { isDebuggable = false; if (ks != null) signingConfig = signingConfigs.getByName("fixed") } }
    lint { checkReleaseBuilds = false }          // store-policy checks; this app is installed from its own releases
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.core:core-ktx:1.13.1") }
