allprojects {
    repositories {
        google()
        mavenCentral()
        // libadb-android (self-ADB path) is published on JitPack.
        maven { url = uri("https://jitpack.io") }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
