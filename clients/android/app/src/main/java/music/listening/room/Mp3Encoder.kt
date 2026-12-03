package music.listening.room

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaFormat
import de.sciss.jump3r.mp3.*
import de.sciss.jump3r.mpg.MPGLib
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** The room can supply AAC if the device has no decoder for an original. */
internal class UnsupportedCardAudio(cause: Exception? = null) :
    CardTrackProblem("This phone could not decode the room's audio.", cause)

internal object Mp3Encoder {
    /** Require both an MPEG audio container and a Layer III frame (which may follow tags or padding). */
    fun isMp3(descriptor: FileDescriptor): Boolean {
        val metadata = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        try {
            metadata.setDataSource(descriptor)
            if (metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) != "audio/mpeg") return false
            extractor.setDataSource(descriptor)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/mpeg"
            } ?: return false
            extractor.selectTrack(index)
            val packet = ByteBuffer.allocate(16 * 1024)
            if (extractor.readSampleData(packet, 0) < 4) return false
            val header = packet.getInt(0)
            return (header ushr 21) == 0x7ff && ((header ushr 17) and 3) == 1
        } catch (_: IOException) {
            return false
        } catch (_: RuntimeException) {
            return false
        } finally {
            extractor.release()
            metadata.release()
        }
    }

    fun convert(source: File, target: File, track: SaveTrack, operation: CardSaveOperation,
                onEncoding: ((Int) -> Unit)? = null) {
        val extractor = MediaExtractor()
        try {
            val decoder = try {
                extractor.setDataSource(source.absolutePath)
                val index = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: throw UnsupportedCardAudio()
                extractor.selectTrack(index)
                val format = extractor.getTrackFormat(index)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                try {
                    format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    codec.configure(format, null, null, 0)
                    codec.start()
                    codec
                } catch (e: Exception) {
                    codec.release()
                    throw e
                }
            } catch (e: Exception) {
                throw UnsupportedCardAudio(e)
            }
            try {
                target.outputStream().buffered().use { output -> encode(extractor, decoder, track, operation, output, onEncoding) }
            } catch (e: MediaCodec.CodecException) {
                throw UnsupportedCardAudio(e)
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun encode(extractor: MediaExtractor, decoder: MediaCodec, track: SaveTrack,
                       operation: CardSaveOperation, output: OutputStream, onEncoding: ((Int) -> Unit)?) {
        val extractorTrack = extractor.sampleTrackIndex.takeIf { it >= 0 } ?: throw UnsupportedCardAudio()
        val inputFormat = extractor.getTrackFormat(extractorTrack)
        val sourceSeconds = if (inputFormat.containsKey(MediaFormat.KEY_DURATION))
            inputFormat.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0 else 0.0
        val report = onEncoding?.takeIf { sourceSeconds > 0 }
        var reported = 0
        report?.invoke(0)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var writer: PcmWriter? = null
        try {
            while (true) {
                operation.check()
                var fedInput = false
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(0)
                    if (index >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                        inputDone = size < 0
                        decoder.queueInputBuffer(index, 0, size.coerceAtLeast(0),
                            if (inputDone) 0 else extractor.sampleTime,
                            if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        fedInput = true
                        if (!inputDone) extractor.advance()
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, if (fedInput) 0 else 1_000)
                if (index < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val format = decoder.getOutputFormat(index)
                        val pcm = writer ?: PcmWriter(format, track, output).also { writer = it }
                        val buffer = decoder.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                        buffer.limit(info.offset + info.size)
                        buffer.position(info.offset)
                        pcm.write(buffer)
                        if (report != null) {
                            val percent = (pcm.seconds * 100 / sourceSeconds).toInt()
                            val milestone = if (percent >= 99) 99 else percent / 5 * 5
                            if (milestone > reported) {
                                reported = milestone
                                report(milestone)
                            }
                        }
                    }
                } finally {
                    decoder.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            (writer ?: throw UnsupportedCardAudio()).finish(track.seconds, sourceSeconds)
        } finally {
            writer?.close()
        }
    }

    private class PcmWriter(format: MediaFormat, track: SaveTrack, private val output: OutputStream) : Closeable {
        private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        private val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        private val sampleBytes = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> throw UnsupportedCardAudio()
        }
        private val lame = Lame()
        private val flags: LameGlobalFlags
        private val left = IntArray(1152)
        private val right = IntArray(left.size)
        private var totalFrames = 0L
        private val encoded = ByteArray(32 * 1024)
        init {
            val gain = GainAnalysis()
            val bits = BitStream()
            val presets = Presets()
            val internal = QuantizePVT()
            val quantize = Quantize()
            val vbr = VBRTag()
            val version = Version()
            val tags = ID3Tag()
            val mpg = MPGLib()
            val reservoir = Reservoir()
            val takehiro = Takehiro()
            lame.setModules(gain, bits, presets, internal, quantize, vbr, version, tags, mpg)
            bits.setModules(gain, mpg, version, vbr)
            tags.setModules(bits, version)
            presets.setModules(lame)
            quantize.setModules(bits, reservoir, internal, takehiro)
            internal.setModules(takehiro, reservoir, lame.enc.psy)
            reservoir.setModules(bits)
            takehiro.setModules(internal)
            vbr.setModules(lame, bits, version)
            flags = lame.lame_init()
            flags.in_samplerate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            flags.out_samplerate = if (flags.in_samplerate % 48000 == 0) 48000 else 44100
            flags.num_channels = if (channels == 2) 2 else 1
            flags.brate = 192
            flags.quality = 5
            flags.bWriteVbrTag = false
            tags.id3tag_init(flags)
            tags.id3tag_v2_only(flags)
            for ((id, value) in listOf("TIT2" to track.title, "TPE1" to track.artist, "TALB" to track.album)) {
                if (value.isNotBlank()) tags.id3tag_set_textinfo_ucs2(flags, id, "\uFEFF" + value.take(256))
            }
            if (lame.lame_init_params(flags) < 0) throw UserFacingProblem("Could not initialize the MP3 encoder.")
        }

        private fun sample(buffer: ByteBuffer): Int = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) shl 24
            AudioFormat.ENCODING_PCM_16BIT -> buffer.short.toInt() shl 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> ((buffer.get().toInt() and 255) shl 8) or
                ((buffer.get().toInt() and 255) shl 16) or (buffer.get().toInt() shl 24)
            AudioFormat.ENCODING_PCM_FLOAT -> (buffer.float.coerceIn(-1f, 1f) * Int.MAX_VALUE).toInt()
            else -> buffer.int
        }

        fun write(buffer: ByteBuffer) {
            val frameBytes = channels * sampleBytes
            if (frameBytes <= 0 || buffer.remaining() % frameBytes != 0) throw UnsupportedCardAudio()
            while (buffer.hasRemaining()) {
                val frames = min(left.size, buffer.remaining() / frameBytes)
                for (i in 0 until frames) {
                    if (channels == 2) {
                        left[i] = sample(buffer)
                        right[i] = sample(buffer)
                    } else {
                        var sum = 0L
                        repeat(channels) { sum += sample(buffer) }
                        left[i] = (sum / channels).toInt()
                    }
                }
                totalFrames += frames
                emit(lame.lame_encode_buffer_int(flags, left, right, frames, encoded, 0, encoded.size))
            }
        }

        val seconds get() = totalFrames.toDouble() / flags.in_samplerate

        fun finish(trackSeconds: Double, sourceSeconds: Double) {
            if (totalFrames == 0L || listOf(trackSeconds, sourceSeconds).any {
                    it > 0 && kotlin.math.abs(it - seconds) > 5.5
                }) throw CardTrackProblem("The converted song has an unexpected duration. Check the track in the room and retry.")
            emit(lame.lame_encode_flush(flags, encoded, 0, encoded.size))
        }

        private fun emit(count: Int) {
            if (count < 0) throw UserFacingProblem("MP3 encoding failed. Retry the save.")
            output.write(encoded, 0, count)
        }

        override fun close() { lame.lame_close(flags) }
    }
}
