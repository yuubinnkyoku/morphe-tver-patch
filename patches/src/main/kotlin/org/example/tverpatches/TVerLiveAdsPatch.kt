package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

// TVer 7.2.1 / 7.4.1 keep the real class names.
private const val AD_ROLL_STATE =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/AdRollState;"
private const val LIVE_COMPANION_AD =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/LiveCompanionAD;"

// TVer 7.8.0 (R8) renamed the legacy live controller to i1 and the companion
// ad helper to k, and inlined AdRollState away. The pre-roll decision now
// lives in the controller's setMedia equivalent
// i1.L(i1, STRMedia, Z, Z)V, which builds the Streaks AdParams and calls
// AdParams.skipPreRoll(Z) exactly once; the companion gate became
// k.e(ViewGroup, List, STRAd)Z.
private const val CONTROLLER_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/i1;"
private const val COMPANION_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/legacy/player/live/k;"
private const val AD_PARAMS =
    "Ljp/logiclogic/streaksplayer/player/AdParams;"
private const val STR_MEDIA =
    "Ljp/logiclogic/streaksplayer/model/STRMedia;"
private const val STR_AD =
    "Ljp/logiclogic/streaksplayer/model/STRAd;"

/**
 * Live (realtime / DVR) ad suppression for TVer's legacy live controller.
 *
 * Live playback is driven by the legacy live controller on top of the
 * Streaks player. TVer inserts two client-side ad surfaces there:
 *
 * - CSAI pre-roll: on 7.2.1/7.4.1, setMedia builds the AdParams with
 *   skipPreRoll(!isPlayFromBeginning || AdRollState.getPreRollPlayed()),
 *   so a "play from the beginning" start always queues a pre-roll ad.
 *   Forcing getPreRollPlayed() to true makes that flag always true, which
 *   selects skipPreRoll(true) on every load. The flag already means
 *   "pre-roll has been handled", and stock code itself sets it in
 *   onPreRollSkipped()/onAdRollStarted(PRE_ROLL), so no new state appears.
 *
 *   On 7.8.0 R8 inlined AdRollState away; the same decision is made inline
 *   in i1.L(i1, STRMedia, Z, Z)V (the setMedia equivalent), which calls
 *   AdParams.skipPreRoll(Z) exactly once. The boolean argument register
 *   is dead right before that call, so forcing it to 1 selects
 *   skipPreRoll(true) on every live load, matching the old behavior.
 *   Other skipPreRoll callers (VOD/SDK classes) are left untouched, so
 *   this stays live-only.
 *
 * - Companion ads: onStartAd forwards an ad to the listener only when the
 *   companion gate accepts it. On 7.2.1/7.4.1 that is
 *   LiveCompanionAD.isCompanionAdAvailable(); on 7.8.0 it is
 *   k.e(ViewGroup, List, STRAd)Z. Forcing the gate to false keeps the
 *   stock "companion ad unavailable" branch, which resets the companion
 *   state and notifies the listener with a null ad, so the Compose
 *   companion-ad overlay never receives creative to render.
 *
 * SSAI mid-rolls are stitched into the live stream itself and are NOT
 * touched: removing them would require editing the manifest selector and
 * risks breaking playback (see handleSsaiSessionInvalid auto-reload).
 */
@Suppress("unused")
val tverLiveAdsPatch = bytecodePatch(
    name = "TVer: live pre-roll and companion ad suppression (7.2.1/7.4.1/7.8.0)",
    description = "Skip the client-side pre-roll ad on live/DVR starts and never hand companion ads to the live overlay. SSAI mid-rolls stitched into the stream are out of scope.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1", "7.8.0"))

    execute {
        val adRollState = mutableClassDefByOrNull(AD_ROLL_STATE)
        if (adRollState != null) {
            // TVer 7.2.1 / 7.4.1: real class names, simple getters.
            fun patch(className: String, name: String, smali: String) {
                val cls = mutableClassDefBy(classDefBy(className))
                val method = cls.methods.single { it.name == name }
                requireNotNull(method.implementation)
                method.addInstructions(0, smali.trimIndent())
            }

            // Always treat the pre-roll as already handled -> skipPreRoll(true).
            patch(
                AD_ROLL_STATE,
                "getPreRollPlayed",
                """
                    const/4 v0, 0x1
                    return v0
                """,
            )

            // Never present a companion ad to the live detail overlay.
            patch(
                LIVE_COMPANION_AD,
                "isCompanionAdAvailable",
                """
                    const/4 v0, 0x0
                    return v0
                """,
            )
        } else {
            // TVer 7.8.0: AdRollState was inlined into the controller.
            val controller = mutableClassDefBy(classDefBy(CONTROLLER_7_8_0))
            val setMedia = controller.methods.single {
                it.name == "L" &&
                    it.parameterTypes.map(CharSequence::toString) ==
                    listOf(CONTROLLER_7_8_0, STR_MEDIA, "Z", "Z") &&
                    it.returnType.toString() == "V"
            }
            val implementation =
                requireNotNull(setMedia.implementation) as MutableMethodImplementation

            // The single AdParams.skipPreRoll(Z) call of the live setMedia
            // path. Fail loudly if 7.8.0's structure changed.
            val skipCallIndexes = implementation.instructions.withIndex()
                .filter { (_, instruction) ->
                    val reference =
                        (instruction as? ReferenceInstruction)?.reference as? MethodReference
                    reference?.definingClass == AD_PARAMS && reference?.name == "skipPreRoll"
                }
                .map { it.index }
            check(skipCallIndexes.size == 1) {
                "Expected exactly one AdParams.skipPreRoll call in i1.L; " +
                    "found ${skipCallIndexes.size}"
            }
            val skipCallIndex = skipCallIndexes.single()
            val skipCall =
                implementation.instructions.elementAt(skipCallIndex) as Instruction35c
            check(skipCall.registerCount == 2) {
                "Expected AdParams.skipPreRoll(Z) to pass AdParams + boolean; " +
                    "got ${skipCall.registerCount} registers"
            }
            val booleanRegister = skipCall.registerD
            // Force the dead boolean argument to true right before the call.
            setMedia.addInstructions(
                skipCallIndex,
                if (booleanRegister <= 15) {
                    "const/4 v$booleanRegister, 0x1"
                } else {
                    "const/16 v$booleanRegister, 0x1"
                },
            )

            // Never present a companion ad to the live detail overlay.
            val companion = mutableClassDefBy(classDefBy(COMPANION_7_8_0))
            val isCompanionAdAvailable = companion.methods.single {
                it.name == "e" &&
                    it.parameterTypes.map(CharSequence::toString) ==
                    listOf("Landroid/view/ViewGroup;", "Ljava/util/List;", STR_AD) &&
                    it.returnType.toString() == "Z"
            }
            val companionImplementation = requireNotNull(isCompanionAdAvailable.implementation)
            require(companionImplementation.registerCount >= 1) {
                "k.e needs at least one register for the early return"
            }
            isCompanionAdAvailable.addInstructions(
                0,
                """
                    const/4 v0, 0x0
                    return v0
                """.trimIndent(),
            )
        }
    }
}
