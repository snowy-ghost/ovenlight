// The Java agent that runs the JVM tests a year ahead (app's -Povenlight.clockShiftDays), one jar with ASM in it.
plugins {
    java
}

tasks.compileJava { options.release = 17 }

dependencies {
    implementation(libs.asm)
}

tasks.jar {
    archiveFileName = "clockshift.jar"
    manifest.attributes("Premain-Class" to "clockshift.Agent", "Can-Retransform-Classes" to "true")
    from(configurations.runtimeClasspath.map { jars -> jars.map(::zipTree) })
    exclude("module-info.class", "META-INF/MANIFEST.MF")
}
