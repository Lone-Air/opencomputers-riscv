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

// Compile-only GTNH NotEnoughItems Unofficial (CodeChicken NEI 1.7.10) API stubs (zero runtime
// dependency when NEI is absent, NEVER packaged into mod JARs).
val neiApi = sourceSets.create("neiApi") {
    java.srcDir("src/neiApi/java")
    compileClasspath += sourceSets.getByName("patchedMc").output
    compileClasspath += configurations.getByName("compileClasspath").filter { !it.name.contains("jabel") }
}

tasks.named<JavaCompile>("compileBaublesApiJava") {
    options.release.set(8)
}

tasks.named<JavaCompile>("compileNeiApiJava") {
    options.release.set(8)
}

sourceSets.named("main") {
    compileClasspath += baublesApi.output
    compileClasspath += neiApi.output
}

sourceSets.named("test") {
    compileClasspath += baublesApi.output
    runtimeClasspath += baublesApi.output
    compileClasspath += neiApi.output
    runtimeClasspath += neiApi.output
}

tasks.withType<AbstractArchiveTask>().configureEach {
    exclude("baubles/**")
    exclude("codechicken/**")
}
