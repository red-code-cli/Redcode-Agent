plugins {
    id("opencode.android.feature")
}

android {
    namespace = "ai.opencode.feature.voice"
}

// The graph is acyclic: media, voice, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    implementation(libs.webrtc)
    implementation(libs.androidx.lifecycle.process)
    // Audio in Calls: plays an agent's track on the call's route.
    implementation(libs.media3.exoplayer)
    // Full phone control: media session controls, direct YouTube lookup, scheduled automation.
    implementation(libs.media3.session)
    implementation(libs.jsoup)
    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.mlkit.text.recognition)
    // System back (and predictive back) steps the floating call's card and sheet down.
    implementation(libs.androidx.activity.compose)
    // The real VoiceHapticEngine (Vibrator, ProcessLifecycleOwner) in the ported teardown test.
    testImplementation(libs.robolectric)
}
