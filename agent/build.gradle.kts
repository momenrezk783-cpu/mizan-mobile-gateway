plugins {
    alias(libs.plugins.android.library)
    id("com.google.devtools.ksp") version "2.3.16"
}

android {
    namespace = "io.github.sparkcyf.voicesipagent.agent"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 30
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // api: AgentEngineFactory/AgentRuntime expose agent-core types (TaskEngine, ToolRegistry)
    // to consumers such as :app.
    api(project(":agent-core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    // Room/WorkManager versions declared inline so the shared catalog stays untouched
    // (it carries unrelated dirty-tree changes that ship in a separate commit).
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    ksp("androidx.room:room-compiler:2.8.5")
    testImplementation(libs.junit)
}
