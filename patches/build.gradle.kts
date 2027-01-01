group = "app.flip"

patches {
    about {
        name = "Google Voice Relay Patches"
        description = "Relay-only Google Voice patches for Morphe MicroG 8 (MacroDroid + Shizuku wake relay), with default phone app, 911 override, call recording, and debug log"
        source = "https://github.com/deltaxsingh/Voice-Patches-Relay"
        author = "deltaxsingh (based on abegumbo-ui)"
        contact = "na"
        website = "https://github.com/deltaxsingh/Voice-Patches-Relay"
        license = "GPLv3"
    }
}

// Separate configuration so gson is available at runtime for the
// generatePatchesList task but never bundled into the APK.
val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")

dependencies {
    compileOnly(libs.gson)
    patchListGeneratorClasspath(libs.gson)
}

tasks {
    register<JavaExec>("generatePatchesList") {
        description = "Build patch with patch list"

        dependsOn(build)

        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("util.PatchListGeneratorKt")
    }

    // Used by gradle-semantic-release-plugin.
    publish {
        dependsOn("generatePatchesList")
    }
}
