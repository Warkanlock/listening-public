package music.listening.room

import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class Mp3EncoderTest {
    @Test fun mislabeledWavBecomesTaggedLayerThreeAndRejectsShortAudio() {
        val scratch = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav = File.createTempFile("source", ".mp3", scratch)
        val mp3 = File.createTempFile("converted", ".mp3", scratch)
        try {
            val rate = 44100
            val pcm = ByteBuffer.allocate(44 + rate * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.put("RIFF".toByteArray()).putInt(pcm.capacity() - 8).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(rate * 2)
            repeat(rate) { pcm.putShort((kotlin.math.sin(it * 2 * Math.PI * 440 / rate) * 16000).toInt().toShort()) }
            wav.writeBytes(pcm.array())
            assertFalse(wav.inputStream().use { Mp3Encoder.isMp3(it.fd) })
            val track = SaveTrack("/api/audio/1", "Mélodie", "Artist", "Album", 1.0)
            Mp3Encoder.convert(wav, mp3, track, CardSaveOperation())
            assertTrue(mp3.inputStream().use { Mp3Encoder.isMp3(it.fd) })
            val padded = File.createTempFile("padded", ".mp3", scratch)
            try {
                padded.outputStream().use { output ->
                    output.write(ByteArray(512))
                    mp3.inputStream().use { it.copyTo(output) }
                }
                assertTrue("MP3 after leading padding", padded.inputStream().use { Mp3Encoder.isMp3(it.fd) })
            } finally {
                padded.delete()
            }
            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(mp3.absolutePath)
                assertEquals("audio/mpeg", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
                assertEquals(track.title, metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
                val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                assertTrue(duration in 1000..1150)
            } finally {
                metadata.release()
            }
            try {
                Mp3Encoder.convert(wav, mp3, track.copy(seconds = 15.0), CardSaveOperation())
                fail("A truncated conversion was accepted")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("duration"))
            }
        } finally {
            wav.delete()
            mp3.delete()
        }
    }
}
