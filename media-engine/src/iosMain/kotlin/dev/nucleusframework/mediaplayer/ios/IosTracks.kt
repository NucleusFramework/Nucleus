@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVAssetVariant
import platform.AVFoundation.AVMediaCharacteristicAudible
import platform.AVFoundation.AVMediaCharacteristicLegible
import platform.AVFoundation.AVMediaSelectionGroup
import platform.AVFoundation.AVMediaSelectionOption
import platform.AVFoundation.AVMetadataExtraAttributeInfoKey
import platform.AVFoundation.AVMetadataItem
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemLegibleOutput
import platform.AVFoundation.AVPlayerItemLegibleOutputPushDelegateProtocol
import platform.AVFoundation.AVPlayerItemLegibleOutputTextStylingResolutionSourceAndRulesOnly
import platform.AVFoundation.AVPlayerItemMetadataOutput
import platform.AVFoundation.AVPlayerItemMetadataOutputPushDelegateProtocol
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVTimedMetadataGroup
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addOutput
import platform.AVFoundation.asset
import platform.AVFoundation.currentMediaSelection
import platform.AVFoundation.estimatedDataRate
import platform.AVFoundation.extendedLanguageTag
import platform.AVFoundation.mediaSelectionGroupForMediaCharacteristic
import platform.AVFoundation.preferredMaximumResolution
import platform.AVFoundation.preferredPeakBitRate
import platform.AVFoundation.removeOutput
import platform.AVFoundation.selectMediaOption
import platform.AVFoundation.stringValue
import platform.AVFoundation.textStylingResolution
import platform.AVFoundation.variants
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSAttributedString
import platform.darwin.NSObject
import platform.darwin.dispatch_get_main_queue
import kotlin.math.roundToInt

/**
 * The tracks of an iOS session, on the main queue: the stream's variants ("v:<i>", a choice caps
 * AVPlayer's adaptation: it offers no more), its audio and subtitle selection options ("a:<i>",
 * "t:<i>", the stream's default audio and no subtitles at first), or a file's own tracks; the cues of
 * the selected subtitles through an `AVPlayerItemLegibleOutput` (the player draws none).
 */
internal class IosTracks(
    private val listener: SessionListener,
) {
    private var hasVideo = false
    private var videoTrack: AVAssetTrack? = null
    private var audioTrack: AVAssetTrack? = null
    private var variants: List<AVAssetVariant> = emptyList()
    private var audioGroup: AVMediaSelectionGroup? = null
    private var audioOptions: List<AVMediaSelectionOption> = emptyList()
    private var textGroup: AVMediaSelectionGroup? = null
    private var textOptions: List<AVMediaSelectionOption> = emptyList()
    private var variant = -1
    private var legible: AVPlayerItemLegibleOutput? = null
    private val legibleDelegate = LegibleDelegate { shown -> cues(shown) }
    private var reported: List<MediaTrack>? = null
    private var reportedCues: List<SubtitleCue>? = null
    private var currentItem: AVPlayerItem? = null

    /** An adaptive stream (variants or selection groups): no audio mix applies to it. */
    val isStream: Boolean get() = variants.isNotEmpty() || audioGroup != null || textGroup != null

    fun prepare(
        item: AVPlayerItem,
        hasVideo: Boolean,
        videoTrack: AVAssetTrack?,
        audioTrack: AVAssetTrack?,
    ) {
        currentItem = item
        this.hasVideo = hasVideo
        this.videoTrack = videoTrack
        this.audioTrack = audioTrack
        val asset = item.asset
        variants =
            (asset as? AVURLAsset)?.variants.orEmpty().mapNotNull { it as? AVAssetVariant }.filter { v ->
                v.videoAttributes?.presentationSize?.useContents { width > 0.0 } == true
            }
        audioGroup = asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicAudible)
        audioOptions = audioGroup.offered()
        textGroup = asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible)
        textOptions = textGroup.offered()
        audioGroup?.let { g -> g.defaultOption?.let { item.selectMediaOption(it, g) } }
        textGroup?.let { g ->
            item.selectMediaOption(null, g)
            attachLegible(item)
        }
    }

    fun report(
        item: AVPlayerItem,
        size: Pair<Int, Int>,
    ) {
        val out = mutableListOf<MediaTrack>()
        if (hasVideo) {
            if (variants.isNotEmpty()) {
                variants.forEachIndexed { i, v ->
                    val (w, h) =
                        v.videoAttributes!!.presentationSize.useContents {
                            width.roundToInt() to
                                height.roundToInt()
                        }
                    val selected = if (variant >= 0) i == variant else w == size.first && h == size.second
                    out += MediaTrack("v:$i", TrackType.VIDEO, null, null, w, h, v.peakBitRate.toInt(), selected)
                }
            } else {
                videoTrack?.let {
                    out +=
                        MediaTrack(
                            "v:0",
                            TrackType.VIDEO,
                            null,
                            it.extendedLanguageTag,
                            size.first,
                            size.second,
                            it.estimatedDataRate.toInt(),
                            true,
                        )
                }
            }
        }
        val selection = item.currentMediaSelection
        if (audioOptions.isNotEmpty()) {
            val chosen = audioGroup?.let { selection.selectedMediaOptionInMediaSelectionGroup(it) }
            audioOptions.forEachIndexed { i, o ->
                out += MediaTrack("a:$i", TrackType.AUDIO, o.displayName, o.extendedLanguageTag, selected = o == chosen)
            }
        } else {
            audioTrack?.let {
                out +=
                    MediaTrack(
                        "a:0",
                        TrackType.AUDIO,
                        null,
                        it.extendedLanguageTag,
                        bitrate = it.estimatedDataRate.toInt(),
                        selected = true,
                    )
            }
        }
        if (textOptions.isNotEmpty()) {
            val chosen = textGroup?.let { selection.selectedMediaOptionInMediaSelectionGroup(it) }
            textOptions.forEachIndexed { i, o ->
                out += MediaTrack("t:$i", TrackType.TEXT, o.displayName, o.extendedLanguageTag, selected = o == chosen)
            }
        }
        if (out == reported) return
        reported = out
        listener.onTracks(out)
    }

    fun select(
        item: AVPlayerItem,
        id: String,
        size: Pair<Int, Int>,
    ) {
        val index = id.substringAfter(':').toIntOrNull() ?: return
        when (id.substringBefore(':')) {
            "v" -> {
                val v = variants.getOrNull(index) ?: return
                variant = index
                // AVPlayer only lets an app cap its adaptation: at this variant's size and bit rate.
                item.preferredMaximumResolution = v.videoAttributes!!.presentationSize
                item.preferredPeakBitRate = v.peakBitRate
            }
            "a" -> audioGroup?.let { g -> audioOptions.getOrNull(index)?.let { item.selectMediaOption(it, g) } }
            "t" ->
                textGroup?.let { g ->
                    textOptions.getOrNull(index)?.let {
                        item.selectMediaOption(it, g)
                        refreshCues(item)
                    }
                }
        }
        report(item, size)
    }

    fun clear(
        item: AVPlayerItem,
        type: TrackType,
        size: Pair<Int, Int>,
    ) {
        when (type) {
            TrackType.AUDIO -> audioGroup?.let { g -> g.defaultOption?.let { item.selectMediaOption(it, g) } }
            TrackType.VIDEO -> {
                variant = -1
                item.preferredMaximumResolution = CGSizeMake(0.0, 0.0)
                item.preferredPeakBitRate = 0.0
            }
            TrackType.TEXT -> {
                textGroup?.let { item.selectMediaOption(null, it) }
                cues(emptyList())
            }
        }
        report(item, size)
    }

    /**
     * A legible output delivers a cue once: after a seek back into one it already delivered, it
     * says nothing. A new output delivers the cues at the current time again.
     */
    fun refreshCues(item: AVPlayerItem) {
        if (legible == null || !textSelected(item)) return
        attachLegible(item)
    }

    fun release() {
        legible?.let { out ->
            out.setDelegate(null, null)
            currentItem?.removeOutput(out)
        }
        legible = null
        currentItem = null
    }

    private fun attachLegible(item: AVPlayerItem) {
        legible?.let { old ->
            old.setDelegate(null, null)
            item.removeOutput(old)
        }
        legible =
            AVPlayerItemLegibleOutput().also {
                // Our cues are drawn by the surface: the player draws none.
                it.suppressesPlayerRendering = true
                // Styles from the file only: the player's own subtitle style stands for the user's.
                it.textStylingResolution = AVPlayerItemLegibleOutputTextStylingResolutionSourceAndRulesOnly
                it.setDelegate(legibleDelegate, dispatch_get_main_queue())
                item.addOutput(it)
            }
    }

    private fun textSelected(item: AVPlayerItem): Boolean =
        textGroup?.let { item.currentMediaSelection.selectedMediaOptionInMediaSelectionGroup(it) } != null

    private fun cues(cues: List<SubtitleCue>) {
        val item = currentItem
        val shown = if (item != null && textSelected(item)) cues else emptyList()
        if (shown == reportedCues) return
        reportedCues = shown
        listener.onStyledCues(shown)
    }
}

/** Options a user would choose: not the machine-translated subtitles the system adds. */
private fun AVMediaSelectionGroup?.offered(): List<AVMediaSelectionOption> =
    this
        ?.options
        .orEmpty()
        .mapNotNull { it as? AVMediaSelectionOption }
        .filter { !it.hasMediaCharacteristic("public.machine-generated") }

private class LegibleDelegate(
    private val onCues: (List<SubtitleCue>) -> Unit,
) : NSObject(),
    AVPlayerItemLegibleOutputPushDelegateProtocol {
    override fun legibleOutput(
        output: AVPlayerItemLegibleOutput,
        didOutputAttributedStrings: List<*>,
        nativeSampleBuffers: List<*>,
        forItemTime: CValue<CMTime>,
    ) {
        onCues(didOutputAttributedStrings.mapNotNull { (it as? NSAttributedString)?.toSubtitleCue() })
    }
}

/** Timed ID3 frames ("id3/TXXX") as playback reaches them: frame id, description, text, start (ms). */
internal class MetadataDelegate(
    private val onId3: (value: String, id: String, data: String, atMs: Long) -> Unit,
) : NSObject(),
    AVPlayerItemMetadataOutputPushDelegateProtocol {
    override fun metadataOutput(
        output: AVPlayerItemMetadataOutput,
        didOutputTimedMetadataGroups: List<*>,
        fromPlayerItemTrack: AVPlayerItemTrack?,
    ) {
        for (group in didOutputTimedMetadataGroups.mapNotNull { it as? AVTimedMetadataGroup }) {
            val at = group.timeRange.useContents { (CMTimeGetSeconds(start.readValue()) * MS_PER_S + EPSILON).toLong() }
            // ID3 frames only: the other key spaces carry no event of the stream.
            val frames =
                group.items.mapNotNull { it as? AVMetadataItem }.filter { it.identifier?.startsWith(ID3) == true }
            for (item in frames) {
                val info = item.extraAttributes?.get(AVMetadataExtraAttributeInfoKey) as? String
                onId3(item.identifier!!.removePrefix(ID3), info.orEmpty(), item.stringValue.orEmpty(), at)
            }
        }
    }
}

private const val ID3 = "id3/"
private const val MS_PER_S = 1000.0
private const val EPSILON = 1e-6
