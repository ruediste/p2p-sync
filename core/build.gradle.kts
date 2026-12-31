// Used by the Android build only, the desktop uses pom.xml
plugins {
    `java-library`
    alias(libs.plugins.protobuf)
}

// "build" would be mixed up with the directories of Maven
layout.buildDirectory = rootProject.layout.buildDirectory.dir("core")

dependencies {
    api(libs.protobuf.java)
    api(libs.slf4j.api)
    implementation(libs.jmdns)
    implementation(libs.zxing)
    implementation(libs.bouncycastle)
}

// The tests are run by Maven
sourceSets.test {
    java.setSrcDirs(emptyList<String>())
    resources.setSrcDirs(emptyList<String>())
}

// Shown in the app, see LegalTexts
tasks.processResources {
    from("../web") {
        include("terms.md", "privacy.md")
        into("legal")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }
}
