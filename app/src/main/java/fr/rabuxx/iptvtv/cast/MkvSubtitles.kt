package fr.rabuxx.iptvtv.cast

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Inflater

/**
 * Lit les sous-titres texte (SRT, ASS, WebVTT) d'un fichier MKV. Les images et le son sont sautés
 * sans être lus : parcourir un film entier reste rapide.
 */
class MkvSubtitles(private val file: File) : SubtitleReader {

    private class Track {
        var number = 0L
        var type = 0L
        var codec = ""
        var name: String? = null
        var language = "eng" // valeur par défaut de la norme Matroska
        var forced = false
        var compression = -1L
        var header = ByteArray(0)
    }

    override fun tracks(): SubtitleTracks {
        val found = mutableListOf<Track>()
        walk(found, onBlock = null)
        val subtitles = found.filter { it.type == TYPE_SUBTITLE }
        return SubtitleTracks(
            text = subtitles.filter(::isText).map { SubtitleTrack(it.number, it.language, it.name, it.forced) },
            images = subtitles.count { !isText(it) },
        )
    }

    override fun cues(): Map<Long, List<SubtitleCue>> {
        val found = mutableListOf<Track>()
        val result = mutableMapOf<Long, MutableList<SubtitleCue>>()
        walk(found) { track, startMs, durationMs, data ->
            val text = decode(track, data)
            if (text != null) {
                result.getOrPut(track.number) { mutableListOf() } += SubtitleCue(startMs, durationMs?.let { startMs + it }, text)
            }
        }
        return result
    }

    private fun isText(track: Track) = track.codec.startsWith("S_TEXT/") || track.codec == "S_ASS" || track.codec == "S_SSA"

    private fun decode(track: Track, data: ByteArray): String? {
        val raw = when (track.compression) {
            -1L -> data
            0L -> inflate(data)
            3L -> track.header + data
            else -> return null
        }
        val text = raw.toString(Charsets.UTF_8).trimEnd('\u0000')
        return if (track.codec.endsWith("ASS") || track.codec.endsWith("SSA")) assToText(text) else text
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inflater = Inflater().apply { setInput(data) }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) break
                out.write(buffer, 0, n)
            }
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    /**
     * Parcourt les éléments un par un. Avec [onBlock] nul, s'arrête à la première image.
     * Un fichier abîmé ou tronqué garde ce qui a été lu avant l'erreur.
     */
    private fun walk(tracks: MutableList<Track>, onBlock: ((Track, Long, Long?, ByteArray) -> Unit)?) {
        Reader(file).use { r ->
            var scaleNs = 1_000_000L
            var clusterTime = 0L
            var pending: Triple<Track, Long, ByteArray>? = null
            var duration: Long? = null

            fun ms(ticks: Long) = ticks * scaleNs / 1_000_000
            fun flush() {
                pending?.let { (track, start, data) -> onBlock?.invoke(track, ms(start), duration?.let(::ms), data) }
                pending = null
                duration = null
            }

            try {
                while (r.position < r.length) {
                    val id = r.id()
                    val size = r.size()
                    if (id == CLUSTER && onBlock == null) return
                    // La durée peut précéder ou suivre le bloc : on attend la fin du groupe
                    if (id != BLOCK && id != BLOCK_DURATION && (id == BLOCK_GROUP || id == CLUSTER || id == SIMPLE_BLOCK)) flush()
                    if (id in CONTAINERS) {
                        if (id == TRACK_ENTRY) tracks += Track()
                        if (id == COMPRESSION) tracks.lastOrNull()?.compression = 0
                        continue
                    }
                    if (size < 0) return // taille inconnue ailleurs que sur un conteneur : illisible
                    val end = r.position + size
                    val track = tracks.lastOrNull()
                    when (id) {
                        TIMECODE_SCALE -> scaleNs = r.number(size)
                        CLUSTER_TIME -> clusterTime = r.number(size)
                        BLOCK_DURATION -> duration = r.number(size)
                        TRACK_NUMBER -> track?.number = r.number(size)
                        TRACK_TYPE -> track?.type = r.number(size)
                        FLAG_FORCED -> track?.forced = r.number(size) == 1L
                        CODEC_ID -> track?.codec = r.text(size)
                        TRACK_NAME -> track?.name = r.text(size)
                        LANGUAGE, LANGUAGE_BCP47 -> track?.language = r.text(size)
                        COMPRESSION_ALGO -> track?.compression = r.number(size)
                        COMPRESSION_SETTINGS -> track?.header = r.bytes(size)
                        BLOCK, SIMPLE_BLOCK -> {
                            val number = r.size()
                            val target = tracks.firstOrNull { it.number == number && it.type == TYPE_SUBTITLE && isText(it) }
                            if (target != null && size < MAX_SUBTITLE_BYTES) {
                                val offset = ((r.byte() shl 8) or r.byte()).toShort()
                                r.byte() // drapeaux
                                pending = Triple(target, clusterTime + offset, r.bytes(end - r.position))
                                if (id == SIMPLE_BLOCK) flush()
                            }
                        }
                    }
                    r.position = end
                }
            } catch (e: EOFException) {
                // fichier tronqué
            }
            flush()
        }
    }

    /** Lecture avec un petit tampon : on ne charge que les en-têtes, pas la vidéo. */
    private class Reader(file: File) : Closeable {
        private val input = RandomAccessFile(file, "r")
        private val buffer = ByteArray(1024)
        private var bufferStart = 0L
        private var bufferSize = 0
        val length = input.length()
        var position = 0L

        fun byte(): Int {
            if (position < bufferStart || position >= bufferStart + bufferSize) {
                input.seek(position)
                bufferStart = position
                bufferSize = input.read(buffer).coerceAtLeast(0)
                if (bufferSize == 0) throw EOFException()
            }
            return buffer[(position++ - bufferStart).toInt()].toInt() and 0xFF
        }

        fun bytes(size: Long): ByteArray {
            if (size < 0 || size > MAX_SUBTITLE_BYTES || position + size > length) throw EOFException()
            return ByteArray(size.toInt()) { byte().toByte() }
        }

        fun number(size: Long): Long = bytes(size).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }

        fun text(size: Long): String = bytes(size).toString(Charsets.UTF_8).trimEnd('\u0000')

        fun id(): Long {
            val first = byte()
            val extra = Integer.numberOfLeadingZeros(first) - 24
            if (extra > 3) throw EOFException() // plus aligné : fichier abîmé
            var value = first.toLong()
            repeat(extra) { value = (value shl 8) or byte().toLong() }
            return value
        }

        /** Taille d'un élément, ou -1 si elle est inconnue. */
        fun size(): Long {
            val first = byte()
            val extra = Integer.numberOfLeadingZeros(first) - 24
            if (extra > 7) throw EOFException()
            var value = (first and (0x7F shr extra)).toLong()
            repeat(extra) { value = (value shl 8) or byte().toLong() }
            return if (value == (1L shl (7 * (extra + 1))) - 1) -1 else value
        }

        override fun close() = input.close()
    }

    private companion object {
        const val TYPE_SUBTITLE = 17L
        const val MAX_SUBTITLE_BYTES = 1_000_000L

        const val CLUSTER = 0x1F43B675L
        const val TRACK_ENTRY = 0xAEL
        const val BLOCK_GROUP = 0xA0L
        const val COMPRESSION = 0x5034L
        const val TIMECODE_SCALE = 0x2AD7B1L
        const val CLUSTER_TIME = 0xE7L
        const val BLOCK = 0xA1L
        const val SIMPLE_BLOCK = 0xA3L
        const val BLOCK_DURATION = 0x9BL
        const val TRACK_NUMBER = 0xD7L
        const val TRACK_TYPE = 0x83L
        const val FLAG_FORCED = 0x55AAL
        const val CODEC_ID = 0x86L
        const val TRACK_NAME = 0x536EL
        const val LANGUAGE = 0x22B59CL
        const val LANGUAGE_BCP47 = 0x22B59DL
        const val COMPRESSION_ALGO = 0x4254L
        const val COMPRESSION_SETTINGS = 0x4255L

        /** Segment, infos, pistes, clusters… : on entre dedans au lieu de les sauter. */
        val CONTAINERS = setOf(
            0x18538067L, 0x1549A966L, 0x1654AE6BL, CLUSTER, TRACK_ENTRY, BLOCK_GROUP,
            0x6D80L, 0x6240L, COMPRESSION,
        )
    }
}
