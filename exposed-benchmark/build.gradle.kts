plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":benchmark-convention"))
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.java.time)
}
