plugins {
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.0.2"
    id("com.gradleup.shadow") version "9.6.1"
}

repositories {
    mavenCentral()
    gradlePluginPortal()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // Pinned to the exact Paper API version that './gradlew dependencies --configuration compileClasspath' resolved from the old dynamic range (26.2 plus a plus sign). Why: a dynamic range silently moves to whatever Paper publishes last, so two compiles could use different APIs; a fixed version keeps every compile identical. Re-pin on purpose when updating Paper.
    compileOnly("io.papermc.paper:paper-api:26.2.build.133-stable")
    // 'implementation' makes the shadow plugin bundle HikariCP into the -all jar. Deploy only that jar: the thin jar has no HikariCP and would fail with NoClassDefFoundError on the server.
    implementation("com.zaxxer:HikariCP:7.1.0")
}

java {
    // Compile with the JDK 26 that is installed. The class files are pinned to Java 25 by the 'release' option below.
    toolchain.languageVersion = JavaLanguageVersion.of(26)
}

// Emit Java 25 class files (major version 69) and expose only the Java 25 API, even though the compiler is JDK 26.
// Why: the Paper 26.2 server runs Java 25, and a JVM refuses class files newer than itself, so a release 26 jar (version 70) would fail to load with UnsupportedClassVersionError.
tasks.withType<JavaCompile> {
    options.release = 25
}

tasks {
    runServer {
        // Configure the Minecraft version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        minecraftVersion("26.2")
        // Note: by default this dev server runs on the Java 26 toolchain, so it cannot reveal a Java 25 class-version problem. Verify the built -all jar on a real Java 25 server (plan Task 1 real-server check).
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        // Replaces the version placeholder in plugin.yml with the Gradle project version. plugin.yml now uses the placeholder (it was hard-coded before, so this expand step changed nothing).
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
