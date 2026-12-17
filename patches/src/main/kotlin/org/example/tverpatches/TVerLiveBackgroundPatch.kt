package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference

private const val HOLD =
    "Lorg/example/tverpatches/extension/LiveBackgroundHold;"

// TVer 7.2.1 / 7.4.1 keep the real class/field names.
private const val LEGACY_CONTROLLER =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/LivePlaybackControllerView;"
private const val LEGACY_IS_BACKGROUNDED_FIELD =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/LivePlaybackControllerView;->isBackgrounded:Z"

// TVer 7.8.0 renamed the legacy live controller to i1 (R8): toBackground()
// became Z1()V and isBackgrounded became the w:Z field. The structure is
// identical: Z1 sets w=1 first, onStop(Landroidx/lifecycle/w;)V early-returns
// while w is set, and the onResume equivalent (x(Landroidx/lifecycle/w;)V)
// clears it again.
private const val CONTROLLER_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/i1;"
private const val IS_BACKGROUNDED_FIELD_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/i1;->w:Z"

/**
 * Keep live (realtime / DVR) playback running only when the app itself
 * leaves the foreground, and restore stock behavior for in-app navigation.
 *
 * The legacy live controller pauses the Streaks player and usually releases
 * it via its toBackground() equivalent, which every background path funnels
 * through: onPause/onStop (lifecycle), onShowModal and the screen-recording
 * suspend fallback. Prepending a bridge call turns it into a no-op only
 * when LiveBackgroundHold.shouldHold(view) reports that the whole app is
 * going to the background (host activity lifecycle no longer RESUMED, or
 * entering picture-in-picture).
 *
 * Effects:
 *  - Home gesture / recents: a backgrounded live stream keeps playing
 *    audio, and system PiP receives the still-playing video.
 *  - In-app navigation (live tab -> episode detail, zapping cards, ...):
 *    the Activity stays resumed, so stock pause + release runs again.
 *  - Modal sheets and screen-recording suspension also keep stock
 *    behavior because the Activity stays resumed in those flows.
 *
 * Notes:
 *  - Audio focus handling is untouched; another app taking focus still
 *    pauses the stream through the audio-focus gate.
 *  - TVer ships no media foreground service. Android may freeze the cached
 *    process after a while (Android 12+ cached-app freezer), which ends
 *    background audio until the app is foregrounded again. PiP keeps the
 *    process alive because the activity stays visible.
 *  - destroy()/stopVideo(true) on teardown is NOT stubbed, so navigation
 *    away from the live screen still releases the player normally.
 */
@Suppress("unused")
val tverLiveBackgroundPatch = bytecodePatch(
    name = "TVer: keep live playback in background (7.2.1/7.4.1/7.8.0)",
    description = "Live/DVR streams keep playing (audio, and video via PiP) when the app itself is backgrounded, e.g. Home gesture, while in-app navigation and modal sheets pause/release them as in the stock app.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1", "7.8.0"))
    extendWith("extensions/extension.mpe")

    execute {
        // Marking the isBackgrounded flag mirrors what the stock body does
        // first. onStop() early-returns while the flag is set; without it, a
        // Home/PiP transition that skips the stock body falls through to
        // onStop's direct pause(), which stops the held stream a moment
        // after the pause-side hold. The onResume equivalent clears it.
        val legacyController = mutableClassDefByOrNull(LEGACY_CONTROLLER)
        if (legacyController != null) {
            val toBackground =
                legacyController.methods.single { it.name == "toBackground" }
            val impl = requireNotNull(toBackground.implementation)
            require(impl.registerCount >= 2) {
                "toBackground must have one free local register"
            }
            val first = toBackground.getInstruction(0)
            toBackground.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p0}, $HOLD->shouldHold(Ljava/lang/Object;)Z
                    move-result v0
                    if-eqz v0, :stock_background
                    const/4 v0, 0x1
                    iput-boolean v0, p0, $LEGACY_IS_BACKGROUNDED_FIELD
                    return-void
                """.trimIndent(),
                ExternalLabel("stock_background", first),
            )
        } else {
            // TVer 7.8.0: LivePlaybackControllerView -> i1, toBackground()
            // -> Z1()V (registers 12, one `this` argument, so v0 is a free
            // local), isBackgrounded -> w:Z.
            val controller = mutableClassDefBy(classDefBy(CONTROLLER_7_8_0))
            val toBackground = controller.methods.single {
                it.name == "Z1" &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType.toString() == "V"
            }
            val impl = requireNotNull(toBackground.implementation)
            require(impl.registerCount >= 2) {
                "Z1 must have one free local register"
            }
            // Fail loudly unless Z1 really is the toBackground funnel: the
            // stock body must set w:Z itself, and onStop must exist with the
            // lifecycle guard that reads it.
            check(impl.instructions.any { instruction ->
                val field = (instruction as? ReferenceInstruction)
                    ?.reference as? FieldReference
                field?.definingClass == CONTROLLER_7_8_0 && field?.name == "w"
            }) { "Z1 does not write i1.w; refusing to inject" }
            controller.methods.single {
                it.name == "onStop" &&
                    it.parameterTypes.map(CharSequence::toString) ==
                    listOf("Landroidx/lifecycle/w;")
            }
            val first = toBackground.getInstruction(0)
            toBackground.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p0}, $HOLD->shouldHold(Ljava/lang/Object;)Z
                    move-result v0
                    if-eqz v0, :stock_background
                    const/4 v0, 0x1
                    iput-boolean v0, p0, $IS_BACKGROUNDED_FIELD_7_8_0
                    return-void
                """.trimIndent(),
                ExternalLabel("stock_background", first),
            )
        }
    }
}
