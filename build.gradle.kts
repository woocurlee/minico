import java.time.Instant
import java.util.Properties
import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("org.springframework.boot") version "3.2.5"
    id("io.spring.dependency-management") version "1.1.4"
    kotlin("jvm") version "1.9.23"
    kotlin("plugin.spring") version "1.9.23"
    id("org.jlleitschuh.gradle.ktlint") version "12.1.2"
}

group = "com.minico"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-aop")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.eclipse.angus:angus-mail")
    implementation("org.xerial:sqlite-jdbc:3.45.3.0")
    implementation("org.mongodb:bson") // reads dump archives; not the database driver
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<KotlinCompile> {
    kotlinOptions {
        freeCompilerArgs += "-Xjsr305=strict"
        jvmTarget = "17"
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

ktlint {
    version.set("1.4.1")
    android.set(false)
    outputToConsole.set(true)
    ignoreFailures.set(false)

    filter {
        exclude("**/generated/**")
        include("**/kotlin/**")
    }
}

val generatedBuildInfoDir = layout.buildDirectory.dir("generated/resources/build-info")

val generateBuildInfo by tasks.registering {
    outputs.dir(generatedBuildInfoDir)
    outputs.upToDateWhen { false }

    doLast {
        fun gitValue(vararg arguments: String): String =
            try {
                val process =
                    ProcessBuilder("git", *arguments)
                        .directory(project.projectDir)
                        .redirectErrorStream(true)
                        .start()
                val value =
                    process.inputStream
                        .bufferedReader()
                        .readText()
                        .trim()
                if (process.waitFor() == 0 && value.isNotBlank()) value else "unknown"
            } catch (_: Exception) {
                "unknown"
            }

        val output = generatedBuildInfoDir.get().file("META-INF/minico-build.properties").asFile
        output.parentFile.mkdirs()
        output.writer().use { writer ->
            Properties()
                .apply {
                    setProperty("version", project.version.toString())
                    setProperty("commitSha", gitValue("rev-parse", "HEAD"))
                    setProperty("branch", gitValue("branch", "--show-current"))
                    setProperty("buildTime", Instant.now().toString())
                }.store(writer, "minico build metadata")
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(generateBuildInfo)
    from(generatedBuildInfoDir)
}

tasks.bootJar {
    project.findProperty("bootJarOutputDir")?.toString()?.let {
        destinationDirectory.set(file(it))
    }
}
