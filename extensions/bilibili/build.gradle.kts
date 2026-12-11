import com.android.build.api.dsl.ApplicationExtension

dependencies {
    implementation(project(":extensions:shared:library"))
    compileOnly(libs.annotation)
    compileOnly(libs.morphe.extensions.library)
}

configure<ApplicationExtension> {
    namespace = "app.morphe.extension.bilibili"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
