// The fixture account and its library: a signed-in iCloud account that never reaches Apple, with bundled photos and a
// video as Java resources. Tests, store screenshots and the benchmark and profile builds use it; a release never
// does (`:app:checkReleaseExcludesFixtures`).
plugins {
    alias(libs.plugins.alba.android.library)
}

android {
    namespace = "me.lvca.alba.fixture"
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":protocol-icloud-web"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
