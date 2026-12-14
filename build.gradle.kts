import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

// Compile-only Baubles 1.0.1.10 / GTNH Baubles-Expanded 2.x API stubs (zero runtime dependency,
// stripped by FML @Optional.Interface when Baubles is absent, and NEVER packaged into mod JARs).
val baublesApi = sourceSets.create("baublesApi") {
    java.srcDir("src/baublesApi/java")
    compileClasspath += sourceSets.getByName("patchedMc").output
    compileClasspath += configurations.getByName("compileClasspath").filter { !it.name.contains("jabel") }
}

tasks.named<JavaCompile>("compileBaublesApiJava") {
    options.release.set(8)
}

sourceSets.named("main") {
    compileClasspath += baublesApi.output
}

sourceSets.named("test") {
    compileClasspath += baublesApi.output
    runtimeClasspath += baublesApi.output
}

tasks.withType<AbstractArchiveTask>().configureEach {
    exclude("baubles/**")
}
