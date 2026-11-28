plugins {
  base
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.ktlint) apply false
  alias(libs.plugins.detekt) apply false
  alias(libs.plugins.kover) apply false
  alias(libs.plugins.shadow) apply false
  alias(libs.plugins.benchmark) apply false
}

allprojects {
  group = "uk.ac.ic.doc"
  version = "2.0.0"
}

subprojects {
  tasks.withType<Test>().configureEach {
    useJUnitPlatform()
  }
}

tasks.register("test") {
  group = "verification"
  description = "Runs all backend module tests."
  dependsOn(":core:test", ":tfl:test", ":server:test")
}

tasks.register("lint") {
  group = "verification"
  description = "Runs Kotlin formatting and static analysis checks."
}
