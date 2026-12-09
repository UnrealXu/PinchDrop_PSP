plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.xibihe.pinchdrop.pico"
    compileSdk = 35
    buildToolsVersion = "35.0.1"

    defaultConfig {
        applicationId = "com.xibihe.pinchdrop.pico"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters.add("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
    androidResources {
        noCompress += listOf("ply", "sog", "spz")
    }
}

val sceneSource = rootProject.layout.projectDirectory.dir("../Vision/App/SceneAssets")
val galleryAssets = layout.buildDirectory.dir("generated/galleryAssets")
val prepareGallery by tasks.registering(Exec::class) {
    val script = rootProject.layout.projectDirectory.file("prepare_assets.py")
    inputs.file(script)
    inputs.dir(sceneSource)
    inputs.dir(rootProject.layout.projectDirectory.dir("../Phone"))
    inputs.files(rootProject.file("../LICENSE"), rootProject.file("../NOTICE"))
    outputs.dir(galleryAssets)
    val python = providers.environmentVariable("PINCHDROP_PYTHON").orElse(
        if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    )
    commandLine(python.get(), script.asFile, sceneSource.asFile, galleryAssets.get().asFile)
}
android.sourceSets["main"].assets.srcDir(galleryAssets)
tasks.named("preBuild") { dependsOn(prepareGallery) }

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("org.opencv:opencv:4.12.0")
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.spatial.bom))
    implementation("com.pico.spatial.ml:securemr")
    implementation("com.pico.spatial.ml:readback")
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    implementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)
}

configurations.all {
    resolutionStrategy {
        exclude("androidx.compose.ui", "ui")
        exclude("androidx.compose.ui", "ui-graphics")
        exclude("androidx.compose.ui", "ui-text")
        exclude("androidx.compose.foundation", "foundation")
    }
}
