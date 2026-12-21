import com.android.build.api.dsl.LibraryExtension

apply(plugin = "com.android.library")

// The rules of a server outage: when a server counts as silent, when new connections to it are held back, when it is checked.
// Pure Kotlin on the JDK, no Android API: the whole module is covered by JVM tests. The Windows twin is Kvn.Outage;
// both are held to shared/outage-cases.json.
extensions.configure<LibraryExtension> {
    namespace = "io.github.zapretkvn.outage"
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
    add("testImplementation", "junit:junit:4.13.2")
    add("testImplementation", "org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
}
