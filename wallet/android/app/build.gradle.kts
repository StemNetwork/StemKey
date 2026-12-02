plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val walletAbis = providers.gradleProperty("walletAbis").orElse("arm64-v8a,x86_64")
val walletAcceptance = providers.gradleProperty("walletAcceptance").map { it.toBooleanStrict() }.orElse(false)
val walletPasskeyRp = providers.gradleProperty("walletPasskeyRpId").orElse("")
val passkeyDomain = walletPasskeyRp.get()
require(passkeyDomain.isEmpty() || (passkeyDomain.length <= 253 &&
    Regex("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}").matches(passkeyDomain))) {
    "walletPasskeyRpId must be the app's HTTPS relying-party domain."
}
val walletLibraries = layout.buildDirectory.dir("generated/wallet-libs")
val walletNative by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("python3", "build-native.py", walletLibraries.get().asFile, walletAbis.get())
    inputs.property("walletAbis", walletAbis)
    inputs.files(rootProject.file("build-native.py"), rootProject.file("pin_sdk.py"),
        rootProject.file("../STEM_REVISION"), rootProject.file("../SDK.lock"),
        rootProject.file("../../contracts/src/capped_token_wire.rs"), rootProject.file("../../contracts/src/collectible_wire.rs"),
        rootProject.file("../../contracts/src/shared_vault_wire.rs"), rootProject.file("../../contracts/src/governance_wire.rs"))
    inputs.files(rootProject.fileTree("../native"))
    outputs.dir(walletLibraries)
}

val ckbLightLibraries = layout.buildDirectory.dir("generated/ckb-light-libs")
val walletCkbLight by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("python3", "build-ckb-light.py", ckbLightLibraries.get().asFile, walletAbis.get())
    inputs.property("walletAbis", walletAbis)
    inputs.files(rootProject.file("build-ckb-light.py"), rootProject.file("ckb-light-devnet.patch"))
    outputs.dir(ckbLightLibraries)
}

val walletAssets = layout.buildDirectory.dir("generated/ccc-assets")
val walletCcc by tasks.registering(Exec::class) {
    val source = rootProject.file("../ccc")
    workingDir(source)
    commandLine("npm", "run", "build", "--", "--outfile=${walletAssets.get().file("transaction.js").asFile}")
    inputs.files(source.resolve("package.json"), source.resolve("package-lock.json"), source.resolve("transaction.mjs"))
    outputs.dir(walletAssets)
}

android {
    namespace = "org.stem.wallet"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.stem.wallet"
        minSdk = 28
        targetSdk = 36
        versionCode = 6
        versionName = "0.1.5"
        val revision = rootProject.file("../STEM_REVISION").readText().trim()
        buildConfigField("String", "STEM_REVISION", "\"$revision\"")
        buildConfigField("String", "WALLET_PASSKEY_RP_ID", "\"$passkeyDomain\"")
        resValue("string", "wallet_passkey_asset_statements", if (passkeyDomain.isEmpty()) "[]"
            else "[{\\\"include\\\":\\\"https://$passkeyDomain/.well-known/assetlinks.json\\\"}]")
        ndk { abiFilters += walletAbis.get().split(",") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (walletAcceptance.get()) testApplicationId = "org.stem.wallet.dev.acceptance.test"
    }
    buildTypes { debug { applicationIdSuffix = if (walletAcceptance.get()) ".dev.acceptance" else ".dev" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("main").jniLibs.srcDirs(walletLibraries, ckbLightLibraries)
    sourceSets.getByName("main").assets.srcDir(walletAssets)
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.gms:play-services-auth:21.4.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.03.00"))
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
tasks.named("preBuild") { dependsOn(walletNative, walletCkbLight, walletCcc) }
