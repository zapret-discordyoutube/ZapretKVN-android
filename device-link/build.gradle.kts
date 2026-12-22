import com.android.build.api.dsl.LibraryExtension

apply(plugin = "com.android.library")

// The device link: the phone and the PC of one person control each other (docs/DEVICE_LINK.md). Kotlin on the JDK, no Android API,
// so the whole module is covered by JVM tests. The Windows twin is Kvn.Link; both are held to shared/device-link-cases.json.
extensions.configure<LibraryExtension> {
    namespace = "io.github.zapretkvn.devicelink"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    add("implementation", "org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    add("testImplementation", "junit:junit:4.13.2")
}
