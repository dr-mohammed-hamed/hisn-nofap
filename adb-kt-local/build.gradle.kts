import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    api(project(":spake2-compat"))
    api(libs.kotlinx.coroutines.core)
    api(libs.okio)
    api(libs.bouncycastle.prov)
    api(libs.bouncycastle.pkix)
    api(libs.bouncycastle.tls)

    testImplementation(libs.junit)
}
