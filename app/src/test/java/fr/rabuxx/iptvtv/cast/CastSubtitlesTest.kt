package fr.rabuxx.iptvtv.cast

import fr.rabuxx.iptvtv.data.SubtitleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.DeflaterOutputStream

class CastSubtitlesTest {

    // ---- Petit MKV fabriqué à la main ----

    private fun el(id: Long, vararg content: ByteArray): ByteArray {
        val body = content.fold(ByteArray(0)) { a, b -> a + b }
        val idBytes = generateSequence(id) { it shr 8 }.takeWhile { it > 0 }.map { it.toByte() }.toList().reversed().toByteArray()
        val size = byteArrayOf(0x10 or (body.size shr 24), body.size shr 16, body.size shr 8, body.size)
        return idBytes + size + body
    }

    private fun byteArrayOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun num(v: Int) = byteArrayOf(v shr 8, v)
    private fun block(track: Int, time: Int, data: ByteArray) = byteArrayOf(0x80 or track, time shr 8, time, 0) + data
    private fun zlib(text: String) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(text.toByteArray()) } }.toByteArray()

    private fun track(number: Int, type: Int, codec: String, vararg extra: ByteArray) =
        el(0xAE, el(0xD7, num(number)), el(0x83, num(type)), el(0x86, codec.toByteArray()), *extra)

    private fun sample(): File {
        val zlibCompression = el(0x6D80, el(0x6240, el(0x5034, el(0x4254, num(0)))))
        val tracks = el(
            0x1654AE6B,
            track(1, 1, "V_MPEG4/ISO/AVC"),
            track(2, 17, "S_TEXT/UTF8", el(0x22B59C, "fre".toByteArray()), zlibCompression),
            track(3, 17, "S_TEXT/ASS", el(0x536E, "Forced".toByteArray()), el(0x22B59C, "fre".toByteArray()), el(0x55AA, num(1))),
            track(4, 17, "S_HDMV/PGS"),
        )
        val cluster = el(
            0x1F43B675,
            el(0xE7, num(1000)),
            el(0xA3, block(1, 0, ByteArray(5000))),
            el(0xA0, el(0xA1, block(2, 500, zlib("Été"))), el(0x9B, num(2000))),
            // Durée placée avant le bloc
            el(0xA0, el(0x9B, num(1000)), el(0xA1, block(3, 0, "0,0,Default,,0,0,0,,{\\i1}Salut,\\Ntoi".toByteArray()))),
        )
        return File.createTempFile("film", ".mkv").apply {
            deleteOnExit()
            writeBytes(el(0x1A45DFA3, num(1)) + el(0x18538067, tracks, cluster))
        }
    }

    @Test
    fun pistesEtTextesDUnMkv() {
        val subtitles = CastSubtitles(MkvSubtitles(sample()))
        assertEquals(listOf(2L, 3L), subtitles.tracks.text.map { it.id })
        assertEquals(1, subtitles.tracks.images)
        assertEquals("WEBVTT\n\n00:00:01.500 --> 00:00:03.500\nÉté\n\n", subtitles.webVtt(2))
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nSalut,\ntoi\n\n", subtitles.webVtt(3))
    }

    @Test
    fun fichierTronqueSansPlantage() {
        val file = sample().apply { writeBytes(readBytes().copyOf(900)) }
        assertEquals(2, CastSubtitles(MkvSubtitles(file)).tracks.text.size)
        assertEquals("WEBVTT\n\n", CastSubtitles(MkvSubtitles(file)).webVtt(2))
    }

    @Test
    fun texteNettoyePourLaChromecast() {
        val vtt = toWebVtt(listOf(SubtitleCue(0, null, "{\\an8}<i>A</i> & <font color=\"red\">B</font> 1 < 2\n\nC"), SubtitleCue(3_000, 3_000, "vide")))
        assertEquals("WEBVTT\n\n00:00:00.000 --> 00:00:03.000\n<i>A</i> &amp; B 1 &lt; 2\nC\n\n", vtt)
    }

    @Test
    fun pisteParDefautSelonLesReglages() {
        val fr = SubtitleTrack(1, "fre", null)
        val forced = SubtitleTrack(2, "fra", "FR Forced")
        val en = SubtitleTrack(3, "eng", null)
        val all = listOf(forced, fr, en)
        assertEquals(fr, defaultSubtitle(SubtitleMode.French, all))
        assertEquals(en, defaultSubtitle(SubtitleMode.English, all))
        assertEquals(forced, defaultSubtitle(SubtitleMode.Auto, all))
        assertNull(defaultSubtitle(SubtitleMode.Auto, listOf(fr, en)))
        assertNull(defaultSubtitle(SubtitleMode.Off, all))
        assertEquals("Français", subtitleLabel(fr, 0))
    }

    @Test
    fun serveurLocalAvecSousTitres() {
        val file = sample()
        val server = LocalFileServer()
        try {
            val url = server.serve(file, "video/x-matroska", CastSubtitles(MkvSubtitles(file)), "127.0.0.1")!!
            val vtt = URL(LocalFileServer.subtitleUrl(url, 2)).openConnection() as HttpURLConnection
            assertEquals("*", vtt.getHeaderField("Access-Control-Allow-Origin"))
            assertTrue(vtt.inputStream.readBytes().toString(Charsets.UTF_8).contains("Été"))
            val check = (URL(url).openConnection() as HttpURLConnection).apply { requestMethod = "OPTIONS" }
            assertEquals(204, check.responseCode)
            assertEquals(file.length(), URL(url).openStream().use { it.readBytes() }.size.toLong())
        } finally {
            server.stop()
        }
    }

    @Test
    fun texteDUnMp4() {
        assertEquals("Oui", timedText(byteArrayOf(0, 3, 'O'.code, 'u'.code, 'i'.code, 9, 9), 7))
        assertEquals("", timedText(byteArrayOf(0, 0), 2))
    }
}
