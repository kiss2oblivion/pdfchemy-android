import java.security.MessageDigest

plugins {
    id("com.android.library")

}

android {
    namespace = "com.pdfchemy.pdfjail"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
        aidl = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/LICENSE-LGPL-3.txt"
            excludes += "/META-INF/LICENSE-LGPL-2.1.txt"
            excludes += "/META-INF/LICENSE.txt"
            excludes += "/META-INF/NOTICE.txt"
            excludes += "/META-INF/LICENSE"
            excludes += "/META-INF/NOTICE"
            excludes += "/META-INF/LICENSE.md"
            excludes += "/META-INF/LICENSE-notice.md"
            excludes += "/META-INF/NOTICE.md"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/LICENSE-W3C-TEST"
        }
    }
}

configurations.configureEach {
    exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    exclude(group = "org.bouncycastle", module = "bcpkix-jdk15to18")
    exclude(group = "org.bouncycastle", module = "bcutil-jdk15to18")
}

dependencies {
    implementation("com.google.guava:guava:33.7.2-android")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.robolectric:robolectric:4.11.1")
    testImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation(project(":pdf-ipc"))
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation(project(":tesseract-wrapper"))
    implementation("androidx.annotation:annotation:1.9.1")
    
    // Parser dependencies belong exclusively to pdfjail/
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    implementation("com.vladsch.flexmark:flexmark:0.64.8")
    implementation("com.vladsch.flexmark:flexmark-html2md-converter:0.64.8")
    implementation("org.jsoup:jsoup:1.23.2") { version { strictly("1.23.2") } } // Upstream #2556 fix; regression test guards resolved artifact.
    
    // Jackson for text formats
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.18.11")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-csv:2.18.11")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.18.11")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-xml:2.18.11")
    // Android has no StAX API; Jackson/Woodstox assume the JDK supplies it.
    implementation("javax.xml.stream:stax-api:1.0-2")
}

tasks.withType<Test>().configureEach {
    val benignCorpus = rootProject.file("app-host/src/androidTest/assets/vanguard-benign")
    inputs.dir(benignCorpus).withPropertyName("benignPdfCorpus")
    systemProperty("benignPdfCorpus", benignCorpus.absolutePath)
}

val pinnedTesseractSha256 = "ef7a618021f07d98bbebdc99884ffd7c0458e4b89b277f34227c26ab2b00909e"

val pinnedOcrModels = mapOf(
    "ron" to "9adfde6b51ba4b97efd10ea37c3070fd3fc2bad7815e81f5c3c198cd96216cc9",
    "fra" to "ced037562e8c80c13122dece28dd477d399af80911a28791a66a63ac1e3445ca",
    "deu" to "19d219bbb6672c869d20a9636c6816a81eb9a71796cb93ebe0cb1530e2cdb22d",
    "spa" to "6f2e04d02774a18f01bed44b1111f2cd7f3ba7ac9dc4373cd3f898a40ea6b464"
)

val verifyTesseractAarHash = tasks.register("verifyTesseractAarHash") {
    description = "Enforces executable policy: verifies the vendored Tesseract4Android AAR SHA-256 against pinned cryptographic hash."
    val aarFile = file("libs/tesseract4android-4.9.0-inmemory.aar")
    inputs.file(aarFile)
    inputs.property("pinnedTesseractSha256", pinnedTesseractSha256)
    inputs.property("pinnedOcrModels", pinnedOcrModels)
    inputs.files(pinnedOcrModels.keys.map { file("src/main/assets/tessdata/$it.traineddata") })
    outputs.upToDateWhen { true }
    doLast {
        if (!aarFile.exists()) {
            throw GradleException("Vendored Tesseract4Android AAR is missing at ${aarFile.absolutePath}")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = aarFile.readBytes()
        val hashBytes = digest.digest(bytes)
        val sb = StringBuilder()
        for (b in hashBytes) {
            sb.append(String.format("%02x", b))
        }
        val actualHash = sb.toString()
        if (!actualHash.equals(pinnedTesseractSha256, ignoreCase = true)) {
            throw GradleException(
                "Vendored Tesseract4Android AAR SHA-256 mismatch!\n" +
                "Expected: $pinnedTesseractSha256\n" +
                "Actual:   $actualHash\n" +
                "Build aborted due to untrusted/modified vendored artifact."
            )
        }
        for ((code, expected) in pinnedOcrModels) {
            val model = file("src/main/assets/tessdata/$code.traineddata")
            val actual = MessageDigest.getInstance("SHA-256").digest(model.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(actual == expected) { "Tesseract language model hash mismatch: $code" }
        }
        logger.lifecycle("verifyTesseractAarHash: Verified tesseract4android-4.9.0-inmemory.aar SHA-256 ($actualHash) matches pinned policy.")
    }
}

tasks.matching { it.name.startsWith("compile") || it.name.startsWith("preBuild") }.configureEach {
    dependsOn(verifyTesseractAarHash)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
