package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel

private const val BRIDGE = "Lorg/example/tverpatches/extension/BackGesture;"

// TVer 7.8.0 (R8): androidx.activity.OnBackPressedDispatcher became the
// navigationevent back input Landroidx/navigationevent/j; (its only subclass
// Landroidx/navigationevent/a; adds no methods), ComponentActivity became
// Landroidx/activity/q;, and the Compose players' screen mode lives in the
// ViewModels f5 (live detail) and s7 (episode).
private const val BACK_FUNNEL_7_8_0 = "Landroidx/navigationevent/j;"
private const val COMPONENT_ACTIVITY_7_8_0 = "Landroidx/activity/q;"
private const val LIVE_VIEW_MODEL_7_8_0 =
    "Ljp/hamitv/hamiand1/feature/live/ui/livedetail/f5;"
private const val EPISODE_VIEW_MODEL_7_8_0 =
    "Ljp/hamitv/hamiand1/feature/episode/ui/screen/s7;"
private const val SCREEN_MODE =
    "Ljp/play/tverplayer/player/contract/ScreenMode;"

/**
 * A back gesture inside a fullscreen player leaves fullscreen and keeps
 * playing instead of leaving the player and stopping playback.
 *
 * 7.2.1/7.4.1: androidx.activity.OnBackPressedDispatcher.onBackPressed() is
 * the single funnel of every back gesture: both the legacy
 * Activity.onBackPressed() chain and the API 33+ predictive-back
 * OnBackInvokedCallback bridge of ComponentActivity forward into it, before
 * any enabled callback (fragment back stacks, Compose handlers) runs. The
 * bridge captures the 7.4.1 Compose player's PlayerUiState through its
 * setVisibility funnel.
 *
 * 7.8.0: the funnel is Landroidx/navigationevent/j;->a()V (reached from
 * ComponentActivity.onBackPressed, FragmentActivity, FragmentManager's
 * handleOnBackPressed and AppCompat's predictive-back bridge alike). The
 * bridge captures the foreground Activity through q.getOnBackPressedDispatcher()
 * and the players' screen modes through the fullscreen funnels
 * f5.n0(ScreenMode) (live/DVR) and s7.R0(ScreenMode, long) (episodes); on
 * back it replays the same funnel with the INLINE mode to leave fullscreen
 * and consumes the gesture.
 *
 * The bridge only consumes the gesture when the screen is landscape, no
 * dialog/sheet window is on top, and a fullscreen player is showing. Every
 * other back gesture, every reflection miss, and TVer 7.2.1's Media3-era
 * VOD player keep stock behavior. All decisions are logged under the
 * MorpheBackGesture tag for device-side diagnosis.
 */
@Suppress("unused")
val tverBackGesturePatch = bytecodePatch(
    name = "TVer: back gesture leaves fullscreen, not the player (7.2.1/7.4.1/7.8.0)",
    description = "A back gesture while a live or episode player is in fullscreen exits fullscreen and keeps playing, instead of leaving the player and stopping playback.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1", "7.8.0"))
    extendWith("extensions/extension.mpe")

    execute {
        val legacyDispatcher =
            mutableClassDefByOrNull("Landroidx/activity/OnBackPressedDispatcher;")
        if (legacyDispatcher != null) {
            // The single funnel of every back gesture. androidx keeps the
            // class name (the bundle also hooks androidx.media3 and Compose
            // classes by their framework names), and the method has at least
            // one local register (the callback iterator), so v0 is safe as
            // scratch.
            val onBackPressed = legacyDispatcher.methods.single {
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

            // Capture the 7.4.1 Compose player's state holder. TVer 7.2.1 has
            // no Compose player, so the hook is optional. This composes with
            // the comment overlay patch, which prepends its own call to the
            // same method: the patcher caches one MutableClass per type, so
            // both prepends land in the same body.
            val playerUiState = mutableClassDefByOrNull(
                "Ljp/play/tverplayer/player/ui/compose/state/PlayerUiState;",
            )
            if (playerUiState != null) {
                val setVisibility = playerUiState.methods.single {
                    it.name == "setVisibility" &&
                        it.parameterTypes.map(CharSequence::toString) ==
                            listOf("Ljp/play/tverplayer/player/ui/compose/widget/VisibilityState;")
                }
                // Verified on 7.4.1: direct method, .registers 3 (v0 is a
                // free local). The prepend passes p0 (the holder) and p1
                // (the state), and needs no scratch register.
                check(setVisibility.implementation?.registerCount == 3) {
                    "Unexpected PlayerUiState.setVisibility shape; refusing to inject"
                }
                setVisibility.addInstructions(
                    0,
                    "invoke-static {p0, p1}, $BRIDGE->notePlayerUiState(Ljava/lang/Object;Ljava/lang/Object;)V",
                )
            }
            return@execute
        }

        // TVer 7.8.0: navigationevent back input. Its only subclass
        // (Landroidx/navigationevent/a;) adds no methods, so hooking the
        // base a()V catches every dispatch.
        val funnel = mutableClassDefByOrNull(BACK_FUNNEL_7_8_0) ?: return@execute
        val onBackPressed = funnel.methods.single {
            it.name == "a" &&
                it.parameterTypes.isEmpty() &&
                it.returnType.toString() == "V"
        }
        val backImpl = requireNotNull(onBackPressed.implementation) {
            "navigationevent back input has no code"
        }
        require(backImpl.registerCount >= 2) {
            "navigationevent back input must have a free local register"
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

        // Remember the foreground ComponentActivity. getOnBackPressedDispatcher
        // has no free register (registers 1, ins 1), so the prepend is a
        // single call with p0 = the activity itself. TVer calls this while
        // inflating its tab containers and registering Compose back handlers.
        mutableClassDefByOrNull(COMPONENT_ACTIVITY_7_8_0)?.let { activity ->
            val getter = activity.methods.single {
                it.name == "getOnBackPressedDispatcher" &&
                    it.parameterTypes.isEmpty()
            }
            getter.addInstructions(
                0,
                "invoke-static {p0}, $BRIDGE->rememberActivity(Ljava/lang/Object;)V",
            )
        }

        // Live/DVR fullscreen funnel: f5.n0(ScreenMode) applies the mode to
        // the live detail state (the Compose fullscreen button calls it).
        // Prepend noteLiveScreenMode(p0, p1); no scratch register needed.
        mutableClassDefByOrNull(LIVE_VIEW_MODEL_7_8_0)?.let { viewModel ->
            val applyMode = viewModel.methods.single {
                it.name == "n0" &&
                    it.parameterTypes.map(CharSequence::toString) == listOf(SCREEN_MODE)
            }
            applyMode.addInstructions(
                0,
                "invoke-static {p0, p1}, $BRIDGE->noteLiveScreenMode(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }

        // Episode fullscreen funnel: s7.R0(ScreenMode, long) applies the
        // mode to the episode player state (the long is only used for
        // tracking). The sibling P0(ScreenMode, long) is tracking-only; R0
        // also writes the state fields, so the hook pins to the name.
        mutableClassDefByOrNull(EPISODE_VIEW_MODEL_7_8_0)?.let { viewModel ->
            val applyMode = viewModel.methods.single {
                it.name == "R0" &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0].toString() == SCREEN_MODE &&
                    it.parameterTypes[1].toString() == "J"
            }
            applyMode.addInstructions(
                0,
                "invoke-static {p0, p1}, $BRIDGE->noteEpisodeScreenMode(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }
    }
}
