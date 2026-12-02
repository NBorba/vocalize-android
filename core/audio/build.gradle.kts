plugins {
    id("vocalize.android.library")
    id("vocalize.android.hilt")
    id("vocalize.android.test")
}

android {
    namespace = "com.nborba.vocalize.core.audio"
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core:common"))
}
