plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "app.noisecut"
    compileSdk = 34
    defaultConfig { applicationId = "app.noisecut"; minSdk = 26; targetSdk = 34; versionCode = 2; versionName = "0.2.0-agen" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { testImplementation("junit:junit:4.13.2") }
