plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.benchmark)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  implementation(project(":core"))
}

benchmark {
  targets {
    register("main")
  }
}
