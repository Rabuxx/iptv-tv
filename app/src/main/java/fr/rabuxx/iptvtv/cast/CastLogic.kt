package fr.rabuxx.iptvtv.cast

/** Ce qu'on envoie à la Chromecast. */
data class CastMedia(
    val title: String,
    val subtitle: String?,
    val image: String?,
    val url: String,
    val extension: String,
    val positionMs: Long,
    /** Chaîne en direct : pas de durée ni d'avance/recul. */
    val live: Boolean = false,
    /** Fichier téléchargé, diffusé par la tablette sur le Wi-Fi local. */
    val local: Boolean = false,
    val subtitles: SubtitleTracks? = null,
)

/** Type du fichier annoncé à la Chromecast. */
fun castContentType(extension: String): String = when (extension.lowercase()) {
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "ts" -> "video/mp2t"
    "m3u8" -> "application/x-mpegURL"
    else -> "video/mp4"
}

/**
 * Adresse à donner à la Chromecast : elle ne lit pas les replays en .ts brut,
 * on demande donc la version HLS (.m3u8) au serveur. Films et épisodes sont inchangés.
 */
fun castUrl(url: String): String =
    if ("/timeshift/" in url && url.endsWith(".ts")) url.removeSuffix(".ts") + ".m3u8" else url
