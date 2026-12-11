package app.morphe.patches.bilibili.voiceover

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patches.all.misc.extension.ExtensionHook
import app.morphe.patches.all.misc.extension.sharedExtensionPatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

private const val EXTENSION = "Lapp/morphe/extension/bilibili/voiceover/BilibiliVoiceOver;"
private const val COMMUNITY_VIDEO_SUBTITLE = "Lcom/bapis/bilibili/community/service/dm/v1/VideoSubtitle;"
private const val API_VIDEO_SUBTITLE = "Lcom/bapis/bilibili/subtitle/VideoSubtitle;"

private val compatibility = Compatibility(
    name = "Bilibili",
    packageName = "tv.danmaku.bili",
    appIconColor = 0x1689D8,
    targets = listOf(AppTarget(version = "9.23.0", minSdk = 24, isExperimental = true))
)

private object MainActivityConstructorFingerprint : Fingerprint(
    definingClass = "Ltv/danmaku/bili/MainActivityV2;",
    name = "<init>",
    returnType = "V",
    parameters = listOf()
)

private fun constructorHookIndex() = MainActivityConstructorFingerprint.method.implementation!!.instructions
    .indexOfFirst { it.opcode == Opcode.INVOKE_DIRECT }
    .also { require(it >= 0) { "Bilibili main activity constructor invocation was not found" } } + 1

private object CommunitySubtitleListFingerprint : Fingerprint(
    definingClass = COMMUNITY_VIDEO_SUBTITLE,
    name = "getSubtitlesList",
    accessFlags = listOf(AccessFlags.PUBLIC),
    returnType = "Ljava/util/List;",
    parameters = listOf()
)

private object ApiSubtitleListFingerprint : Fingerprint(
    definingClass = API_VIDEO_SUBTITLE,
    name = "getSubtitlesList",
    accessFlags = listOf(AccessFlags.PUBLIC),
    returnType = "Ljava/util/List;",
    parameters = listOf()
)

private object IjkPlaybackPositionFingerprint : Fingerprint(
    definingClass = "Lcom/bilibili/ijk/player/IJKMediaPlayer;",
    name = "getCurrentPosition",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "J",
    parameters = listOf()
)

private val bilibiliExtensionPatch = sharedExtensionPatch(
    listOf("bilibili"),
    ExtensionHook(
        MainActivityConstructorFingerprint,
        { method ->
            method.implementation!!.instructions.indexOfFirst { it.opcode == Opcode.INVOKE_DIRECT }
                .also { require(it >= 0) { "Bilibili main activity constructor invocation was not found" } } + 1
        }
    )
)

/**
 * Adds a Bilibili player overlay and Khmer subtitle voice-over. Every host hook is tied to the
 * reviewed 9.23.0 protobuf and activity descriptors; a changed APK fails closed.
 */
@Suppress("unused")
val bilibiliKhmerVoiceOverPatch = bytecodePatch(
    name = "Bilibili Khmer subtitle voice-over",
    description = "Adds a player button and bottom sheet that translate subtitle/CC tracks to Khmer with Google Translate and Khmer TTS.",
    default = false
) {
    dependsOn(bilibiliExtensionPatch)
    compatibleWith(compatibility)

    execute {
        require(packageMetadata.versionName == "9.23.0") {
            "Bilibili Khmer voice-over supports only the reviewed 9.23.0 APK"
        }

        MainActivityConstructorFingerprint.method.addInstruction(
            constructorHookIndex(),
            "invoke-static { p0 }, $EXTENSION->onActivityCreate(Landroid/app/Activity;)V"
        )

        listOf(CommunitySubtitleListFingerprint, ApiSubtitleListFingerprint).forEach { fingerprint ->
            fingerprint.method.apply {
                val returnIndex = implementation!!.instructions.indexOfFirst { it.opcode == Opcode.RETURN_OBJECT }
                require(returnIndex >= 0) { "Bilibili subtitle list return instruction was not found" }
                val register = getInstruction<OneRegisterInstruction>(returnIndex).registerA
                addInstruction(
                    returnIndex,
                    "invoke-static { v$register }, $EXTENSION->onSubtitleTracks(Ljava/util/List;)V"
                )
            }
        }

        IjkPlaybackPositionFingerprint.method.apply {
            val returnIndices = implementation!!.instructions.mapIndexedNotNull { index, instruction ->
                index.takeIf { instruction.opcode == Opcode.RETURN_WIDE }
            }
            require(returnIndices.isNotEmpty()) { "Bilibili IJK playback-position returns were not found" }
            returnIndices.asReversed().forEach { index ->
                val register = getInstruction<OneRegisterInstruction>(index).registerA
                addInstructions(
                    index,
                    """
                        invoke-static { v$register, v${register + 1} }, $EXTENSION->onPlaybackPosition(J)J
                        move-result-wide v$register
                    """
                )
            }
        }
    }
}
