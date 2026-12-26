import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("com.gradleup.shadow")
}

group = "dev.vanadium"
version = property("vanadiumVersion").toString()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") {
        name = "papermc"
    }
}

val paperApiVersion: String by project
val junitVersion: String by project
val chromolyJarPath = (findProperty("chromolyJar")?.toString() ?: "../Chromoly/build/libs/chromoly-1.0.0.jar")
val chromolyJarFile = file(chromolyJarPath)

if (!chromolyJarFile.isFile) {
    logger.warn("Chromoly JAR not found at ${chromolyJarFile.absolutePath}. Pass -PchromolyJar=/path/to/chromoly.jar if located elsewhere.")
}

dependencies {
    implementation(kotlin("stdlib"))

    // Paper 1.21+ API (provided by server at runtime)
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")

    // Chromoly off-heap compute bridge (strictly compileOnly; NEVER shaded)
    compileOnly(files(chromolyJarFile))

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation(files(chromolyJarFile))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(false)
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
        )
    }
}

tasks {
    processResources {
        val props = mapOf("version" to project.version.toString())
        inputs.properties(props)
        filteringCharset = "UTF-8"
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    test {
        useJUnitPlatform()
        jvmArgs(
            "--enable-preview",
            "--enable-native-access=ALL-UNNAMED",
        )
    }

    shadowJar {
        archiveClassifier.set("")
        // Isolate Kotlin stdlib from Chromoly and other plugins; Chromoly itself is compileOnly and never shaded.
        relocate("kotlin", "dev.vanadium.shaded.kotlin")
        exclude("dev/chromoly/**")
        exclude("natives/**")
    }

    jar {
        archiveClassifier.set("thin")
    }

    build {
        dependsOn(shadowJar)
    }
}
