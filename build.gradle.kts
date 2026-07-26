plugins {
    java
}

group = "com.cretezy"
version = "1.0.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
    maven("https://nexus.scarsz.me/content/groups/public/")
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("org.spigotmc:spigot-api:26.2-R0.1-SNAPSHOT")
    compileOnly("com.discordsrv:discordsrv:1.30.5")
    compileOnly("com.github.LlmDl:Towny:0.102.0.13")
    compileOnly("net.kyori:adventure-api:4.26.1")
}

tasks.processResources {
    val properties = mapOf("version" to project.version)
    inputs.properties(properties)
    filesMatching("plugin.yml") {
        expand(properties)
    }
}

tasks.compileJava {
    options.release.set(25)
    options.encoding = "UTF-8"
}
