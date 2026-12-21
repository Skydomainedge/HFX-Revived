import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    java
    alias(libs.plugins.shadow)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    doFirst {
        check(javaCompiler.get().metadata.languageVersion.asInt() == 21)
        check(options.release.get() == 21)
        logger.lifecycle("PC compile: $path JDK=21 release=21 compiler=${javaCompiler.get().executablePath}")
    }
}

tasks.withType<Test>().configureEach {
    doFirst {
        check(javaLauncher.get().metadata.languageVersion.asInt() == 21)
        logger.lifecycle("PC test: $path JDK=21 launcher=${javaLauncher.get().executablePath}")
    }
}

dependencies {
    implementation(project(":pc-engine"))
    testImplementation(libs.junit)
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("hfx-shell")
    archiveClassifier.set("")
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    manifest {
        attributes("Main-Class" to "top.weixiansen574.hybridfilexfer.Main")
    }
}

tasks.test {
    useJUnit()
    testLogging {
        events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
    }
}
