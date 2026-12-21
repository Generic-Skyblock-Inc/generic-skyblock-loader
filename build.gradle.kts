plugins {
    java
}

val loaderModVersion = project.property("loader_mod_version").toString()
val mavenGroup = project.property("maven_group").toString()
val archivesBaseName = project.property("archives_base_name").toString()
val fabricLoaderVersion = project.property("fabric_loader_version").toString()
val asmVersion = project.property("asm_version").toString()
val spongeMixinVersion = project.property("sponge_mixin_version").toString()
val mixinExtrasVersion = project.property("mixin_extras_version").toString()

group = mavenGroup
version = loaderModVersion
base.archivesName.set(archivesBaseName)

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/")
    maven("https://libraries.minecraft.net/") {
        content { includeGroup("com.mojang") }
    }
}

dependencies {
    compileOnly("net.fabricmc:fabric-loader:$fabricLoaderVersion")
    compileOnly("net.fabricmc:sponge-mixin:$spongeMixinVersion")
    compileOnly("io.github.llamalad7:mixinextras-fabric:$mixinExtrasVersion")
    compileOnly("org.ow2.asm:asm:$asmVersion")
    compileOnly("org.ow2.asm:asm-tree:$asmVersion")
    compileOnly("org.ow2.asm:asm-commons:$asmVersion")
    compileOnly("org.ow2.asm:asm-analysis:$asmVersion")
    compileOnly("org.ow2.asm:asm-util:$asmVersion")
    compileOnly("com.mojang:brigadier:1.3.10")

    testImplementation("net.fabricmc:fabric-loader:$fabricLoaderVersion")
    testImplementation("net.fabricmc:sponge-mixin:$spongeMixinVersion")
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-analysis:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation("org.ow2.asm:asm-tree:$asmVersion")
    testImplementation("org.ow2.asm:asm-util:$asmVersion")
    testImplementation("io.github.llamalad7:mixinextras-fabric:$mixinExtrasVersion")
    testImplementation("com.google.guava:guava:33.3.1-jre")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
}

tasks.processResources {
    val props = mapOf("version" to project.version.toString())
    inputs.properties(props)
    filesMatching("fabric.mod.json") {
        expand(props)
    }
}

val ffm = sourceSets.create("ffm") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
}

tasks.named<JavaCompile>("compileFfmJava") {
    javaCompiler.set(javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    options.release.set(22)
}

tasks.jar {
    from(rootProject.file("LICENSE"))
    from(ffm.output)
}

tasks.test {
    dependsOn(tasks.jar)
    useJUnitPlatform()
    systemProperty("gsm.loader.builtJar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    for (key in listOf(
        "gsm.loader.realGsmJar",
        "gsm.loader.realMcJar",
        "gsm.loader.java25Bin",
        "gsm.loader.liveGitHub",
        "gsm.loader.liveMatrix",
        "gsm.loader.mc262Jar",
        "gsm.loader.mc263Jar",
        "gsm.loader.fabricApi262Jar",
        "gsm.loader.fabricApi263Jar",
        "gsm.loader.flkJar"
    )) {
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}
