plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
  alias(libs.plugins.shadow)
}

kotlin {
  jvmToolchain(21)
}

application {
  mainClass.set("journeyplan.MainKt")
}

dependencies {
  implementation(project(":core"))
  implementation(project(":tfl"))
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.core)
  implementation(libs.ktor.client.cio)
  implementation(libs.ktor.client.content.negotiation)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.netty)
  implementation(libs.ktor.server.content.negotiation)
  implementation(libs.ktor.server.html.builder)
  implementation(libs.ktor.serialization.kotlinx.json)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.junit4)
  testRuntimeOnly(libs.junit.vintage)
  testRuntimeOnly(libs.junit.platform.launcher)
  testImplementation(libs.ktor.server.test.host)
}
