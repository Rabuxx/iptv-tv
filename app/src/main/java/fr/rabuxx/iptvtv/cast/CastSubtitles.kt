package fr.rabuxx.iptvtv.cast

import fr.rabuxx.iptvtv.data.SubtitleMode
import java.util.Locale

/** Piste de sous-titres d'un fichier téléchargé. */
data class SubtitleTrack(val id: Long, val language: String?, val name: String?, val forced: Boolean = false)

/** [images] : pistes en images (Blu-ray, DVD), que la Chromecast ne sait pas afficher. */
data class SubtitleTracks(val text: List<SubtitleTrack>, val images: Int = 0)

/** [endMs] nul quand le fichier ne donne pas la durée. */
data class SubtitleCue(val startMs: Long, val endMs: Long?, val text: String)

interface SubtitleReader {
    /** Liste des pistes : rapide, seul le début du fichier est lu. */
    fun tracks(): SubtitleTracks

    /** Tous les textes, par piste : parcourt le fichier entier. */
    fun cues(): Map<Long, List<SubtitleCue>>
}

/** Sous-titres d'un fichier, convertis en WebVTT à la première demande. */
class CastSubtitles(private val reader: SubtitleReader) {
    val tracks: SubtitleTracks = runCatching { reader.tracks() }.getOrDefault(SubtitleTracks(emptyList()))

    private val cues by lazy { runCatching { reader.cues() }.getOrDefault(emptyMap()) }

    /** Bloque le temps de lire le fichier, une seule fois : à appeler hors du thread principal. */
    fun webVtt(trackId: Long): String = toWebVtt(cues[trackId].orEmpty())
}

private const val DEFAULT_CUE_MS = 4_000L

fun toWebVtt(cues: List<SubtitleCue>): String = buildString {
    append("WEBVTT\n\n")
    val sorted = cues.sortedBy { it.startMs }
    sorted.forEachIndexed { i, cue ->
        val text = cleanCue(cue.text)
        val end = cue.endMs ?: minOf(cue.startMs + DEFAULT_CUE_MS, sorted.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE)
        if (text.isNotEmpty() && end > cue.startMs) {
            append(vttTime(cue.startMs)).append(" --> ").append(vttTime(end)).append('\n').append(text).append("\n\n")
        }
    }
}

private fun vttTime(ms: Long): String =
    String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

private val ASS_CODES = Regex("""\{\\[^}]*\}""")
private val OTHER_TAGS = Regex("""</?(?!/?[ibu]>)[A-Za-z][^>]*>""")
private val LONE_AMPERSAND = Regex("""&(?!(amp|lt|gt|nbsp|lrm|rlm);)""")
private val LONE_LESS_THAN = Regex("""<(?!/?[ibu]>)""")

/** Garde l'italique, le gras et le souligné. Une ligne vide couperait le sous-titre : on les retire. */
private fun cleanCue(raw: String): String =
    raw.replace(ASS_CODES, "")
        .replace(OTHER_TAGS, "")
        .replace("-->", "→")
        .replace(LONE_AMPERSAND, "&amp;")
        .replace(LONE_LESS_THAN, "&lt;")
        .lines().map { it.trim() }.filter { it.isNotEmpty() }
        .joinToString("\n")

/** Texte d'une ligne ASS telle que rangée dans un MKV (8 champs avant le texte), ou null pour un dessin. */
fun assToText(line: String): String? {
    val text = line.split(',', limit = 9).getOrNull(8) ?: return null
    if (Regex("""\\p[1-9]""").containsMatchIn(text)) return null
    return text.replace(Regex("""\{[^}]*\}"""), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
}

/** Les MKV utilisent souvent des codes à trois lettres (« fre ») : la Chromecast attend « fr ». */
fun shortLanguage(code: String?): String? = when (val c = code?.lowercase()?.trim()) {
    null, "", "und", "mis", "zxx" -> null
    "fre", "fra" -> "fr"
    "eng" -> "en"
    "spa" -> "es"
    "ger", "deu" -> "de"
    "ita" -> "it"
    "por" -> "pt"
    "dut", "nld" -> "nl"
    "ara" -> "ar"
    "jpn" -> "ja"
    "kor" -> "ko"
    "chi", "zho" -> "zh"
    "rus" -> "ru"
    "tur" -> "tr"
    "pol" -> "pl"
    else -> c
}

fun subtitleLabel(track: SubtitleTrack, index: Int): String {
    val language = shortLanguage(track.language)
        ?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.FRANCE) }
        ?.takeIf { it.isNotBlank() }
        ?.replaceFirstChar { it.uppercase() }
    val name = track.name?.takeIf { it.isNotBlank() && !it.equals(language, ignoreCase = true) }
    val base = listOfNotNull(language, name).joinToString(" · ").ifBlank { "Piste ${index + 1}" }
    return if (isForced(track) && "forc" !in base.lowercase()) "$base · forcés" else base
}

private fun isForced(track: SubtitleTrack) = track.forced || track.name?.contains("forc", ignoreCase = true) == true

/** Piste affichée au démarrage, selon le réglage de l'app. En automatique : seulement les forcés français. */
fun defaultSubtitle(mode: SubtitleMode, tracks: List<SubtitleTrack>): SubtitleTrack? {
    fun inLanguage(code: String) = tracks.filter { shortLanguage(it.language)?.substringBefore('-') == code }
    fun full(code: String) = inLanguage(code).let { list -> list.firstOrNull { !isForced(it) } ?: list.firstOrNull() }
    return when (mode) {
        SubtitleMode.Off -> null
        SubtitleMode.French -> full("fr")
        SubtitleMode.English -> full("en")
        SubtitleMode.Auto -> inLanguage("fr").firstOrNull(::isForced)
    }
}
