package fr.rabuxx.iptvtv.cast

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer

/** Sous-titres texte d'un MP4 (« mov_text »), lus par Android. */
class Mp4Subtitles(private val file: File) : SubtitleReader {

    override fun tracks() = SubtitleTracks(
        open { extractor ->
            textTracks(extractor).map { i ->
                SubtitleTrack(i + 1L, extractor.getTrackFormat(i).getString(MediaFormat.KEY_LANGUAGE), null)
            }
        },
    )

    override fun cues(): Map<Long, List<SubtitleCue>> = open { extractor ->
        textTracks(extractor).associate { i ->
            extractor.selectTrack(i)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val samples = mutableListOf<Pair<Long, String>>()
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                samples += extractor.sampleTime / 1000 to timedText(buffer.array(), size)
                extractor.advance()
            }
            extractor.unselectTrack(i)
            // Chaque texte reste jusqu'au suivant ; un texte vide sert à effacer l'écran
            (i + 1L) to samples.mapIndexed { n, (start, text) -> SubtitleCue(start, samples.getOrNull(n + 1)?.first, text) }
        }
    }

    private fun textTracks(extractor: MediaExtractor) = (0 until extractor.trackCount).filter {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "text/3gpp-tt"
    }

    private fun <T> open(block: (MediaExtractor) -> T): T {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            return block(extractor)
        } finally {
            extractor.release()
        }
    }
}

/** Texte d'un échantillon mov_text : longueur sur deux octets, puis UTF-8, puis d'éventuels styles ignorés. */
fun timedText(data: ByteArray, size: Int): String {
    if (size < 2) return ""
    val length = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
    return String(data, 2, length.coerceAtMost(size - 2), Charsets.UTF_8)
}

/** Lecteur adapté au fichier, reconnu à ses premiers octets, ou null si le format n'en contient pas. */
fun subtitlesOf(file: File): CastSubtitles? {
    val head = ByteArray(8)
    val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
    if (read < 8) return null
    return when {
        head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() ->
            CastSubtitles(MkvSubtitles(file))
        String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> CastSubtitles(Mp4Subtitles(file))
        else -> null
    }
}
