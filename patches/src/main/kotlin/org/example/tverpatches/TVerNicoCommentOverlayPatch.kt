package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

/**
 * Experimental offline-only transparent WebView comments synchronized with TVer.
 * The Android extension has no compile-time dependency on TVer's classes.
 */
@Suppress("unused")
val tverNicoCommentOverlayPatch = bytecodePatch(
    name = "TVer: Nico comment overlay prototype (7.2.1/7.4.1)",
    description = "Experimental transparent WebView with offline test comments and episode playback synchronization.",
    default = false,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1"))
    // The PiP patch supplies TVer's in-app Morphe settings screen.
    dependsOn(tverPipPatch)
    extendWith("extensions/extension.mpe")

    execute {
        // TVer 7.8.0 renamed the media3 frame-release helper and the whole
        // episode video surface this prototype hooks; skip cleanly until
        // the overlay is redesigned for 7.8.0.
        if (mutableClassDefByOrNull(
                "Landroidx/media3/exoplayer/video/VideoFrameReleaseHelper;"
            ) == null
        ) {
            return@execute
        }

        val surfaceType = "Ljp/hamitv/hamiand1/feature/episode/ui/screen/video/EpisodePersistentPlayerSurfaceKt;"
        val holderType = "Ljp/hamitv/hamiand1/feature/episode/ui/screen/video/EpisodeVideoLayerHolder;"
        val hostType = "Ljp/hamitv/hamiand1/feature/episode/ui/screen/video/EpisodePersistentPlayerHostView;"
        val bridgeType = "Lorg/example/tverpatches/extension/NicoOverlayBridge;"

        // Media3 VideoFrameReleaseHelper is used by Streaks Player's
        // jp.logiclogic.streaksplayer.ext.video.e (TVer 7.2.1 / classes6.dex).
        // Its Api30 helper performs the actual Surface.setFrameRate() call.
        // Hook both the constructor (for a valid application Context) and the
        // final frame-rate hint.  With the setting OFF the original float is
        // forwarded unchanged, preserving vanilla video playback behaviour.
        val frameHelperType = "Landroidx/media3/exoplayer/video/VideoFrameReleaseHelper;"
        val helper = mutableClassDefBy(classDefBy(frameHelperType))
        val helperConstructor = helper.methods.single {
            it.name == "<init>" &&
                it.parameterTypes.map(CharSequence::toString) ==
                    listOf("Landroid/content/Context;")
        }
        val ctorImpl = requireNotNull(helperConstructor.implementation) {
            "VideoFrameReleaseHelper(Context) constructor has no code"
        }
        val superCall = ctorImpl.instructions.indexOfFirst { instruction ->
            val method = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            method?.definingClass == "Ljava/lang/Object;" && method.name == "<init>"
        }
        check(superCall >= 0) {
            "VideoFrameReleaseHelper constructor super call not found"
        }
        helperConstructor.addInstructions(superCall + 1,
            "invoke-static {p1}, $bridgeType->rememberVideoFrameRateContext(Landroid/content/Context;)V")

        val api30Type = "Landroidx/media3/exoplayer/video/VideoFrameReleaseHelper" + "\$Api30;"
        val api30 = mutableClassDefBy(classDefBy(api30Type))
        val surfaceHint = api30.methods.single {
            it.name == "setSurfaceFrameRate" &&
                it.parameterTypes.map(CharSequence::toString) ==
                    listOf("Landroid/view/Surface;", "F") &&
                it.returnType.toString() == "V"
        }
        check(surfaceHint.implementation != null) {
            "Media3 Api30.setSurfaceFrameRate(Surface,float) has no code"
        }
        // p1 is the float argument. The bridge rewrites 29.97Hz -> 0Hz
        // only when explicitly enabled, which asks SurfaceFlinger to clear
        // its frame-rate hint instead of forcing another playback cadence.
        surfaceHint.addInstructions(0, """
            invoke-static {p1}, $bridgeType->filterVideoSurfaceFrameRate(F)F
            move-result p1
        """.trimIndent())

        val cls = mutableClassDefBy(classDefBy(surfaceType))
        val update = cls.methods.single {
            it.name == "EpisodePersistentPlayerSurface\$lambda\$5\$0" &&
                it.parameterTypes.map(CharSequence::toString) ==
                    listOf(holderType, "Landroidx/compose/runtime/State;", hostType)
        }
        check(update.implementation?.registerCount == 4) {
            "Unexpected TVer update registers; refusing to inject"
        }
        // Index 2: after host null-check. p0 and p2 still hold original values;
        // later in this method p0 is overwritten, so do NOT hook the method end.
        update.addInstructions(2, """
            invoke-virtual {p0}, $holderType->getController()Ljp/play/tverplayer/player/contract/PlayerController;
            move-result-object v0
            invoke-interface {v0}, Ljp/play/tverplayer/player/contract/PlayerController;->getState()Lkotlinx/coroutines/flow/StateFlow;
            move-result-object v0
            invoke-static {p2, v0}, $bridgeType->bind(Landroid/view/ViewGroup;Ljava/lang/Object;)V
        """.trimIndent())

        val release = cls.methods.single {
            it.name == "EpisodePersistentPlayerSurface\$lambda\$4\$0" &&
                it.parameterTypes.map(CharSequence::toString) == listOf(hostType)
        }
        check(release.implementation != null)
        // The Compose AndroidView onRelease path; insert before setLayer(null).
        release.addInstructions(2,
            "invoke-static {p0}, $bridgeType->unbind(Landroid/view/ViewGroup;)V")

        // Extract the native TVer series/episode metadata for automatic
        // broadcast-EPG matching. The getter is just an iget-object and a
        // return-object on TVer 7.2.1. Capture the StateFlow once, then read
        // updates in the Java extension while the episode player is bound.
        val vmType = "Ljp/hamitv/hamiand1/feature/episode/ui/screen/EpisodeViewModel;"
        val viewModel = mutableClassDefBy(classDefBy(vmType))
        val episodeMeta = viewModel.methods.single {
            it.name == "getEpisodeMeta" && it.parameterTypes.isEmpty() &&
                it.returnType.toString() == "Lkotlinx/coroutines/flow/StateFlow;"
        }
        check(episodeMeta.implementation?.registerCount == 2 &&
              episodeMeta.implementation!!.instructions.size == 2) {
            "Unexpected EpisodeViewModel.getEpisodeMeta; refusing to inject"
        }
        episodeMeta.addInstructions(1,
            "invoke-static {v0}, $bridgeType->rememberEpisodeMetaFlow(Ljava/lang/Object;)V")

        // TVer 7.4.1 funnels every episode player-controls visibility change
        // (tap-to-toggle on the bare video, the 3 s auto-hide tick, picker and
        // seek suspensions, play/pause re-shows) through the single private
        // PlayerUiState.setVisibility(VisibilityState) funnel; its direct and
        // virtual callers were verified to be the only mutators in 7.4.1
        // (classes6.dex). Mirroring that funnel lets the floating comment
        // button show/hide in exact lock-step with the stock controls instead
        // of the extension's independent 5 s fallback timer. The class does
        // not exist in 7.2.1 (Media3 PlayerControlView era), so the hook is
        // optional: the extension falls back to its own tap observer timer.
        val playerUiState = mutableClassDefByOrNull(
            "Ljp/play/tverplayer/player/ui/compose/state/PlayerUiState;")
        if (playerUiState != null) {
            fun <T> T.must(description: String, block: T.() -> Boolean) {
                check(block()) { "$description; refusing to inject" }
            }
            val setVisibility = playerUiState.methods.single {
                it.name == "setVisibility" && it.parameterTypes.map(
                    CharSequence::toString,
                ) == listOf("Ljp/play/tverplayer/player/ui/compose/widget/VisibilityState;")
            }
            // Verified on 7.4.1: direct method, .registers 3 (v0 is a free
            // local), 6 instructions, never inlined by R8 (11 call sites).
            setVisibility.must("Unexpected PlayerUiState.setVisibility shape") {
                implementation?.registerCount == 3
            }
            setVisibility.addInstructions(0, """
                invoke-virtual {p1}, Ljp/play/tverplayer/player/ui/compose/widget/VisibilityState;->getShown()Z
                move-result v0
                invoke-static {v0}, $bridgeType->noteControlsVisible(Z)V
            """.trimIndent())
        }

        // Enhance the existing settings LinearLayout (v7) before the original
        // AlertDialog.Builder.setView() call. This patch runs after PiP because
        // it depends on that patch's generated morpheShowSettingsDialog method.
        val activityType = "Ljp/hamitv/hamiand1/tver/ui/activities/MainActivity;"
        val activity = mutableClassDefBy(classDefBy(activityType))
        val settings = activity.methods.single {
            it.name == "morpheShowSettingsDialog" && it.parameterTypes.isEmpty()
        }
        check(settings.implementation?.registerCount == 9) {
            "Unexpected Morphe settings dialog registers"
        }
        val insertion = settings.implementation!!.instructions.indexOfFirst { instruction ->
            val method = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            method?.definingClass == "Landroid/app/AlertDialog\$Builder;" &&
                method.name == "setView"
        }
        check(insertion >= 0) { "Morphe settings setView call not found" }
        settings.addInstructions(insertion, """
            invoke-static {p0, v7}, $bridgeType->enhanceSettings(Landroid/app/Activity;Landroid/widget/LinearLayout;)Landroid/view/View;
            move-result-object v7
        """.trimIndent())
    }
}
