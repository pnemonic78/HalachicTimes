import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    id("org.jetbrains.kotlin.jvm")
    alias(alibs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = BuildVersions.jvm
    targetCompatibility = BuildVersions.jvm
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(BuildVersions.jvm.toString()))
    }

    sourceSets {
        getByName("main") {
            kotlin {
                srcDir("src/main/java")
            }
        }
    }
}

application {
    mainClass.set("com.github.geonames.JewishCities")
}

tasks.jar {
    manifest {
        attributes("Main-Class" to "com.github.geonames.JewishCities")
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))
    implementation(project(":android-lib:kvm"))

    // Maps
    implementation(alibs.google.maps)

    testImplementation(alibs.bundles.test)
}
