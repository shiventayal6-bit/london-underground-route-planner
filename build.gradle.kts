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
  apply(plugin = "org.jlleitschuh.gradle.ktlint")
  apply(plugin = "io.gitlab.arturbosch.detekt")

  configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    parallel = true
  }

  tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "21"
  }

  tasks.withType<Test>().configureEach {
    useJUnitPlatform()
  }

  tasks.matching { it.name == "check" }.configureEach {
    dependsOn("ktlintCheck", "detekt")
  }
}

tasks.register("test") {
  group = "verification"
  description = "Runs all backend module tests."
  dependsOn(":core:test", ":tfl:test", ":server:test")
}

tasks.register("lint") {
  group = "verification"
  description = "Runs ktlint and detekt for every backend module."
  dependsOn(subprojects.map { "${it.path}:ktlintCheck" })
  dependsOn(subprojects.map { "${it.path}:detekt" })
}

tasks.register<Exec>("buildWeb") {
  group = "build"
  description = "Builds the strict TypeScript frontend and precompressed assets."
  workingDir = rootDir
  commandLine("sh", "-c", "npm ci --prefix web && npm run build --prefix web")
  inputs.files(fileTree("web/src"), fileTree("web/public"), file("web/package.json"), file("web/package-lock.json"))
  outputs.dir("web/dist")
}
