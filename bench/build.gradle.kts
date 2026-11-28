plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.benchmark)
    alias(libs.plugins.allopen)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":tfl"))
    implementation(libs.kotlinx.benchmark.runtime)
}

allOpen {
    annotation("org.openjdk.jmh.annotations.State")
}

benchmark {
    targets {
        register("main")
    }
    configurations {
        named("main") {
            warmups = 2
            iterations = 7
            iterationTime = 250
            iterationTimeUnit = "ms"
            reportFormat = "json"
        }
    }
}
