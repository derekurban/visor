import java.util.Properties

plugins { id("visor.android.application") }

val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}

android {
    namespace = "local.visor.inputsprobe"

    defaultConfig {
        applicationId = "local.visor.inputsprobe"
        versionCode = 1
        versionName = "0.1"
        manifestPlaceholders["mwdatApplicationId"] = local.getProperty("mwdat_application_id", "0")
        manifestPlaceholders["mwdatClientToken"] = local.getProperty("mwdat_client_token", "0")
    }
}

dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.mwdat.inputs)
}
