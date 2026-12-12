plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.chaquopy)
}

android {
    namespace = "com.dpsmpx.socialmediaimage"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.dpsmpx.socialmediaimage"
        minSdk = 30
        targetSdk = 36
        versionCode = 8
        versionName = rootProject.version.toString()
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    lint { warningsAsErrors = true; abortOnError = true; disable += "OldTargetApi"; lintConfig = file("lint.xml") }
}

chaquopy {
    defaultConfig {
        version = "3.12"
        buildPython("python3")
        pip { install("-r", rootProject.file("mobile/requirements-android.txt").path) }
        extractPackages("tools", "schemas")
    }
    sourceSets {
        getByName("main") { srcDir(layout.buildDirectory.dir("generated/python")) }
    }
}

val prepareEngine = tasks.register<Sync>("prepareEngine") {
    from(rootProject.file("tools/cs")) { into("tools/cs"); exclude("**/__pycache__/**") }
    from(rootProject.file("schemas")) { into("schemas") }
    into(layout.buildDirectory.dir("generated/python"))
    doLast {
        destinationDir.resolve("tools/__init__.py").writeText("")
        destinationDir.resolve("schemas/__init__.py").writeText("")
    }
}
val prepareProject = tasks.register<Exec>("prepareProject") {
    val output = layout.buildDirectory.dir("generated/project-assets")
    inputs.files(listOf("data", "content", "website", "assets", "schemas", "templates", "prompts", "docs", "dpprofile", "tools/cs").map { rootProject.fileTree(it) { exclude("**/__pycache__/**") } }, rootProject.file("mobile/tools/package_project.py"))
    outputs.dir(output)
    commandLine("python3", rootProject.file("mobile/tools/package_project.py"), rootProject.projectDir, output.get().asFile)
}
val termuxAssets = layout.buildDirectory.dir("generated/termux-assets")
val prepareTermux = tasks.register<Sync>("prepareTermux") {
    from(rootProject.file("tools/termux/smi-enroll.py"))
    into(termuxAssets)
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addStaticSourceDirectory(layout.buildDirectory.dir("generated/project-assets").get().asFile.path)
    variant.sources.assets?.addStaticSourceDirectory(termuxAssets.get().asFile.path)
}
tasks.named("preBuild") { dependsOn(prepareEngine, prepareProject, prepareTermux) }
tasks.matching { it.name.endsWith("PythonSources") }.configureEach { dependsOn(prepareEngine) }
tasks.matching { it.name.contains("lint", ignoreCase = true) || it.name.endsWith("Assets") && it.name != prepareProject.name }.configureEach { dependsOn(prepareProject, prepareTermux) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.core)
    implementation(libs.jsch)
    implementation(libs.bouncycastle)
    testImplementation(libs.junit)
}

// Разные временные SSH-фикстуры требуют нового прогона, а не старого UP-TO-DATE.
tasks.withType<Test>().configureEach {
    inputs.property("smiSftpFixture", providers.environmentVariable("SMI_SFTP_FIXTURE").orElse(""))
}
