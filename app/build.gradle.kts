plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.monkfitness.app"
    compileSdk = 37

    signingConfigs {
        getByName("debug") {
            // Use a local debug keystore file to ensure consistency between local and CI builds
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "com.monkfitness.app"
        minSdk = 28
        targetSdk = 36
        // Use minutes since a base date for unique version code across CI builds
        versionCode = ((System.currentTimeMillis() - 1735689600000L) / 60000).toInt()
        versionName = "1.0"

        // On by default: the shipped APK carries the Filament character. `-Pmonk.filamentCharacter=false`
        // is the opt-out that builds the 2D renderer.
        val filamentCharacter = (project.findProperty("monk.filamentCharacter") as String?)?.toBoolean() ?: true
        buildConfigField("boolean", "FILAMENT_CHARACTER_ENABLED", filamentCharacter.toString())

        // Experimental: `-Pmonk.clothCharacter=true` dresses the monk in the Blender cloth-sewn
        // asset instead of the cut wardrobe. Off by default, so the shipped look is untouched.
        val clothCharacter = (project.findProperty("monk.clothCharacter") as String?)?.toBoolean() ?: false
        buildConfigField("boolean", "MONK_CLOTH_CHARACTER", clothCharacter.toString())

        ndk {
            abiFilters += "arm64-v8a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        // Required for the R8 debug-gated context-freeze check (BuildConfig.DEBUG) in
        // SkeletonPipeline.runStages — AGP 8 disables BuildConfig generation by default.
        buildConfig = true
    }
    // gltfio memory-maps the character; a compressed asset cannot be mapped.
    androidResources {
        noCompress += "glb"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // Localization (§3): the application-locale API (the app's language picker) is only backward
    // compatible through AppCompat, which is also what stores an app locale below Android 13 — see
    // AppLanguageManager and the AppLocalesMetadataHolderService entry in the manifest.
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.datastore.preferences)

    implementation(libs.mp.android.chart)

    implementation(libs.filament.android)
    implementation(libs.filament.gltfio)

    testImplementation("junit:junit:4.13.2")
    // GltfRig reads the GLB's JSON chunk directly, and Android's org.json is a stub on the JVM.
    testImplementation("org.json:json:20240303")
    // Test-scope only: the Program System schema tests drive migrations and ownership behaviour on a
    // real SQLite engine, because this repository has no Robolectric and no instrumentation source
    // set (there is nowhere else for `androidx.room.testing`'s MigrationTestHelper to run). The app
    // itself never loads this driver.
    testImplementation("org.xerial:sqlite-jdbc:3.53.4.0")
    debugImplementation(libs.androidx.ui.tooling)
}

// The exported schema is committed: it is the physical schema of each version as a diffable file, so a
// later step can prove what a migration changed without a device.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Filament 1.76 and later ship Java 21 bytecode; a 17 test JVM cannot load a class file it cannot
// parse. The app still compiles to 17, and D8 dexes the library's 21 bytecode without complaint.
tasks.withType<Test>().configureEach {
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
    // Character tests measure the shipped GLBs directly, but assets are not a default test input:
    // without this a regenerated `.glb` leaves the task UP-TO-DATE and the suite reports stale numbers.
    inputs.dir(layout.projectDirectory.dir("src/main/assets"))
}

// Filament 1.81 declares kotlin-stdlib 2.4.0, whose metadata the compiler AGP 9.3 ships (2.2.10)
// cannot read; nothing here or in Filament's Java bindings calls a 2.4-only stdlib symbol.
configurations.configureEach {
    resolutionStrategy.force("org.jetbrains.kotlin:kotlin-stdlib:2.2.10")
}
