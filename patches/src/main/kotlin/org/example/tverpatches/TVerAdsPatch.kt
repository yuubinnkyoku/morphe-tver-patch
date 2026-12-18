package org.example.tverpatches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference

// TVer 7.8.0 (R8): PlaybackPolicy -> tver/player/model/b (field a:Z is
// skipPreRoll, the first constructor boolean), AdsPlugin ->
// player/ads/a (its onPlayerCreated became A(player, session)V, invoked by
// the player session's plugin loop through contract/r).
private const val PLAYBACK_POLICY_7_8_0 =
    "Ljp/hamitv/hamiand1/tver/player/model/b;"
private const val ADS_PLUGIN_7_8_0 =
    "Ljp/play/tverplayer/player/ads/a;"

/**
 * Experimental TVer playback-ad suppression.
 * Intentionally does not block arbitrary network requests or touch media streams.
 */
@Suppress("unused")
val tverAdsPatch = bytecodePatch(
    name = "TVer: suppress player ads (7.2.1/7.4.1/7.8.0)",
    description = "Experimentally suppress selected player ad requests and hooks; full ad blocking is not guaranteed.",
    default = true,
) {
    compatibleWith("jp.hamitv.hamiand1"("7.2.1", "7.4.1", "7.8.0"))

    execute {
        val legacyScheduler =
            mutableClassDefByOrNull("Ljp/play/tverplayer/player/ads/DefaultAdScheduler;")
        if (legacyScheduler != null) {
            fun patch(className: String, name: String, smali: String) {
                val cls = mutableClassDefBy(classDefBy(className))
                val method = cls.methods.single { it.name == name }
                requireNotNull(method.implementation)
                method.addInstructions(0, smali.trimIndent())
            }

            patch(
                "Ljp/play/tverplayer/player/ads/DefaultAdScheduler;",
                "shouldRequestPreRoll",
                """
                    const/4 v0, 0x0
                    return v0
                """,
            )
            patch(
                "Ljp/play/tverplayer/player/contract/AdConfig;",
                "getSkipPreRoll",
                """
                    const/4 v0, 0x1
                    return v0
                """,
            )
            patch(
                "Ljp/hamitv/hamiand1/tver/player/model/PlaybackPolicy;",
                "getSkipPreRoll",
                """
                    const/4 v0, 0x1
                    return v0
                """,
            )
            patch(
                "Ljp/play/tverplayer/player/ads/AdsPlugin;",
                "onPlayerCreated",
                "return-void",
            )
            patch(
                "Ljp/play/tverplayer/player/ads/DefaultCompanionAdPresenter;",
                "present",
                "return-void",
            )
            return@execute
        }

        // TVer 7.8.0: PlaybackPolicy was renamed to tver/player/model/b.
        // Its constructor stores p1 into field a:Z, and toString() prints
        // "PlaybackPolicy(skipPreRoll=" + a, so forcing p1 = true at the
        // constructor entry replaces the old getSkipPreRoll -> true hook
        // (the flag is now true everywhere, not just at the read sites).
        val policy = mutableClassDefByOrNull(PLAYBACK_POLICY_7_8_0)
        if (policy != null) {
            check(
                policy.methods.any { method ->
                    method.implementation?.instructions?.any { instruction ->
                        val reference = (instruction as? ReferenceInstruction)
                            ?.reference as? StringReference
                        reference?.string?.contains("skipPreRoll") == true
                    } == true
                },
            ) { "b does not mention skipPreRoll; refusing to inject" }
            val ctor = policy.methods.single {
                it.name == "<init>" &&
                    it.parameterTypes.size == 6 &&
                    it.parameterTypes[0].toString() == "Z"
            }
            requireNotNull(ctor.implementation)
            ctor.addInstructions(0, "const/4 p1, 0x1")
        }

        // TVer 7.8.0: AdsPlugin was renamed to player/ads/a; its
        // onPlayerCreated became A(player, session)V, called by the player
        // session's plugin loop. Returning early stops ad-plugin setup,
        // which also removes the companion-ad presentation path.
        val adsPlugin = mutableClassDefByOrNull(ADS_PLUGIN_7_8_0)
        if (adsPlugin != null) {
            val onPlayerCreated = adsPlugin.methods.single {
                it.name == "A" &&
                    it.parameterTypes.size == 2 &&
                    it.returnType.toString() == "V"
            }
            requireNotNull(onPlayerCreated.implementation)
            onPlayerCreated.addInstructions(0, "return-void")
        }

        // Neither shape matched: nothing to do (clean skip).
    }
}
