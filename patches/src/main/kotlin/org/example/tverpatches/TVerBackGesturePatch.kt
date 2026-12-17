package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel

private const val BRIDGE = "Lorg/example/tverpatches/extension/BackGesture;"

/**
 * A back gesture inside a fullscreen player leaves fullscreen and keeps
 * playing instead of leaving the player and stopping playback.
 *
 * androidx.activity.OnBackPressedDispatcher.onBackPressed() is the single
 * funnel of every back gesture: both the legacy Activity.onBackPressed()
 * chain and the API 33+ predictive-back OnBackInvokedCallback bridge of
 * ComponentActivity forward into it, before any enabled callback (fragment
 * back stacks, Compose handlers) runs. Prepending a bridge call there
 * covers gesture and button navigation in one place, for every activity of
 * the app.
 *
 * The bridge (BackGesture) only consumes the gesture when the screen is
 * landscape, no dialog/sheet window is on top, no in-layout live menu is
 * showing, and a player is visible:
 *
 *  - Live/DVR: it reflectively invokes LivePlaybackControllerView's own
 *    fullscreen handler (after the verified onClickQualityFrame(View)
 *    pattern) and verifies the fullscreen flag flipped off.
 *  - VOD (7.4.1 Compose player): it captures the PlayerUiState holder
 *    through the setVisibility funnel below and invokes its screen-mode
 *    action (applyScreenModeAction was verified to call setVisibility on
 *    7.4.1).
 *
 * Every other back gesture, every reflection miss, and TVer 7.2.1's
 * Media3-era VOD player keep stock behavior. All decisions are logged
 * under the MorpheBackGesture tag for device-side diagnosis.
 */
@Suppress("unused")
val tverBackGesturePatch = bytecodePatch(
    name = "TVer: back gesture leaves fullscreen, not the player (7.2.1/7.4.1)",
    description = "A back gesture while a live or episode player is in fullscreen exits fullscreen and keeps playing, instead of leaving the player and stopping playback.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1"))
    extendWith("extensions/extension.mpe")

    execute {
        // TVer 7.8.0 renamed androidx.activity's OnBackPressedDispatcher
        // (R8), so the back-gesture funnel no longer resolves by name; skip
        // cleanly until the patch is redesigned for 7.8.0 (stock back
        // behavior).
        if (mutableClassDefByOrNull("Landroidx/activity/OnBackPressedDispatcher;") == null) {
            return@execute
        }

        // The single funnel of every back gesture. androidx keeps the class
        // name (the bundle also hooks androidx.media3 and Compose classes by
        // their framework names), and the method has at least one local
        // register (the callback iterator), so v0 is safe as scratch.
        val dispatcher = mutableClassDefBy(classDefBy("Landroidx/activity/OnBackPressedDispatcher;"))
        val onBackPressed = dispatcher.methods.single {
            it.name == "onBackPressed" &&
                it.parameterTypes.isEmpty() &&
                it.returnType.toString() == "V"
        }
        val backImpl = requireNotNull(onBackPressed.implementation) {
            "OnBackPressedDispatcher.onBackPressed has no code"
        }
        require(backImpl.registerCount >= 2) {
            "OnBackPressedDispatcher.onBackPressed must have a free local register"
        }
        val stockBack = onBackPressed.getInstruction(0)
        onBackPressed.addInstructionsWithLabels(
            0,
            """
                invoke-static {p0}, $BRIDGE->onBack(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :stock_back
                return-void
            """.trimIndent(),
            ExternalLabel("stock_back", stockBack),
        )

        // Capture the 7.4.1 Compose player's state holder. TVer 7.2.1 has no
        // Compose player, so the hook is optional. This composes with the
        // comment overlay patch, which prepends its own call to the same
        // method: the patcher caches one MutableClass per type, so both
        // prepends land in the same body.
        val playerUiState = mutableClassDefByOrNull(
            "Ljp/play/tverplayer/player/ui/compose/state/PlayerUiState;",
        )
        if (playerUiState != null) {
            val setVisibility = playerUiState.methods.single {
                it.name == "setVisibility" &&
                    it.parameterTypes.map(CharSequence::toString) ==
                        listOf("Ljp/play/tverplayer/player/ui/compose/widget/VisibilityState;")
            }
            // Verified on 7.4.1: direct method, .registers 3 (v0 is a free
            // local). The prepend passes p0 (the holder) and p1 (the state),
            // and needs no scratch register.
            check(setVisibility.implementation?.registerCount == 3) {
                "Unexpected PlayerUiState.setVisibility shape; refusing to inject"
            }
            setVisibility.addInstructions(
                0,
                "invoke-static {p0, p1}, $BRIDGE->notePlayerUiState(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }
    }
}
