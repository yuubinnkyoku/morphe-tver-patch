package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel

private const val PICKER =
    "Lorg/example/tverpatches/extension/LiveQualityPicker;"
private const val LIVE_VIEW =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/LivePlaybackControllerView;"

// TVer 7.8.0 renamed the legacy live controller to i1 (R8) and turned the
// quality button handler into a posted runnable: z.onClick's quality cases
// post new l0(i1, View, 1), and l0.run() switches on a:I (0 = speed button,
// 1 = quality button) before running the stock quality path.
private const val LIVE_VIEW_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/i1;"
private const val QUALITY_RUNNER_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/l0;"

/**
 * Replaces the legacy live player's fixed quality sheet with the actual
 * per-stream rendition list.
 *
 * 7.2.1/7.4.1: LivePlaybackControllerView.onClickQualityFrame() is the
 * funnel for the LIVE and DVR quality buttons; stock opens a fixed
 * 4-choice sheet (AUTO/HIGH/MIDDLE/LOW) that only nudges a bitrate ceiling
 * and shows the same menu regardless of what the server provides.
 *
 * 7.8.0: the funnel moved to l0.run() (fields a:I = 1 for the quality
 * button, b:i1 = the live controller view, c:View). The injected bridge
 * receives the controller view and enumerates the real renditions from the
 * Streaks SDK (STRPlayBackController.getSwitchableTracks(), the same model
 * classes the VOD picker uses) and pins the chosen track with
 * STRSelectionOverride + updateTrackSelection().
 *
 * Falls back to TVer's original behavior when the bridge returns false
 * (player not attached, no host Activity, reflection failure).
 */
@Suppress("unused")
val tverLiveQualityPickerPatch = bytecodePatch(
    name = "TVer: live resolution quality picker (7.2.1/7.4.1/7.8.0)",
    description = "Choose live/DVR video resolutions from the actual rendition list (Auto, 1080p, 720p, etc.) instead of the fixed 4-choice quality sheet.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1", "7.8.0"))
    extendWith("extensions/extension.mpe")

    execute {
        val legacyView = mutableClassDefByOrNull(LIVE_VIEW)
        if (legacyView != null) {
            val qualityMethod = legacyView.methods.firstOrNull {
                it.name == "onClickQualityFrame" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].toString() == "Landroid/view/View;"
            } ?: return@execute // Older builds keep the stock quality sheet.
            val impl = requireNotNull(qualityMethod.implementation)
            require(impl.registerCount >= 2) {
                "onClickQualityFrame must have one free local register"
            }
            val first = qualityMethod.getInstruction(0)
            qualityMethod.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p0}, $PICKER->open(Ljava/lang/Object;)Z
                    move-result v0
                    if-eqz v0, :stock_quality_menu
                    return-void
                """.trimIndent(),
                ExternalLabel("stock_quality_menu", first),
            )
            return@execute
        }

        // TVer 7.8.0: LivePlaybackControllerView -> i1, the quality button
        // posts l0(i1, View, 1) and l0.run() applies the stock quality path
        // when a:I != 0. Hook run() and hand the controller view (b:i1) to
        // the bridge; a:I == 0 (speed button) keeps the stock path.
        val runner = mutableClassDefByOrNull(QUALITY_RUNNER_7_8_0) ?: return@execute
        check(
            runner.fields.any { it.name == "a" && it.type.toString() == "I" } &&
                runner.fields.any {
                    it.name == "b" && it.type.toString() == LIVE_VIEW_7_8_0
                },
        ) { "l0 does not hold the live controller view; refusing to inject" }
        val runMethod = runner.methods.single {
            it.name == "run" &&
                it.parameterTypes.isEmpty() &&
                it.returnType.toString() == "V"
        }
        val runImpl = requireNotNull(runMethod.implementation)
        require(runImpl.registerCount >= 2) {
            "l0.run must have a free local register"
        }
        val first = runMethod.getInstruction(0)
        runMethod.addInstructionsWithLabels(
            0,
            """
                iget v0, p0, $QUALITY_RUNNER_7_8_0->a:I
                if-eqz v0, :stock_quality_menu
                iget-object v0, p0, $QUALITY_RUNNER_7_8_0->b:$LIVE_VIEW_7_8_0
                invoke-static {v0}, $PICKER->open(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :stock_quality_menu
                return-void
            """.trimIndent(),
            ExternalLabel("stock_quality_menu", first),
        )
    }
}
