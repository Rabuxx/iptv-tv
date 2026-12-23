package fr.rabuxx.iptvtv.cast

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.TextTrackStyle
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import fr.rabuxx.iptvtv.data.SubtitleBackground
import fr.rabuxx.iptvtv.data.SubtitleSettings
import java.io.File
import kotlin.concurrent.thread

/** Piste de sous-titres proposée pendant un cast. */
data class CastTextTrack(val id: Long, val label: String)

/**
 * Envoi vers une Chromecast. Le fichier est lu directement par la Chromecast depuis le serveur :
 * elle utilise la connexion de l'abonnement, et la tablette sert de télécommande.
 * À utiliser depuis le thread principal.
 */
class CastController private constructor(context: Context, private val castContext: CastContext) {

    private val router = MediaRouter.getInstance(context)
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(
            CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID),
        )
        .build()

    private var pending: CastMedia? = null
    private val fileServer = LocalFileServer()
    private val main = Handler(Looper.getMainLooper())
    private var fileRequest = 0
    private var settings = SubtitleSettings()

    var pickerOpen by mutableStateOf(false)
        private set
    var devices by mutableStateOf<List<MediaRouter.RouteInfo>>(emptyList())
        private set
    var connectedTo by mutableStateOf<String?>(null)
        private set
    var title by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var live by mutableStateOf(false)
        private set

    /** Pistes de sous-titres que la Chromecast peut afficher. */
    var textTracks by mutableStateOf<List<CastTextTrack>>(emptyList())
        private set
    var activeTextTrack by mutableStateOf<Long?>(null)
        private set

    /** Pistes en images du fichier, impossibles à afficher. */
    var imageSubtitles by mutableStateOf(0)
        private set

    /** Vrai quand la vidéo vient de la tablette, sans passer par internet. */
    var local by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    var positionMs by mutableStateOf(0L)
        private set
    var durationMs by mutableStateOf(0L)
        private set

    /** Volume de la Chromecast, de 0 à 1. */
    var volume by mutableStateOf(0.0)
        private set

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshDevices()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshDevices()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshDevices()
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val remote = client ?: return
            playing = remote.isPlaying
            durationMs = remote.streamDuration
            textTracks = remote.mediaInfo?.mediaTracks.orEmpty()
                .filter { it.type == MediaTrack.TYPE_TEXT }
                .mapIndexed { i, track -> CastTextTrack(track.id, track.name ?: track.language ?: "Piste ${i + 1}") }
            activeTextTrack = remote.mediaStatus?.activeTrackIds?.firstOrNull { id -> textTracks.any { it.id == id } }
            // Session reprise après une fermeture de l'app : le titre vient de la Chromecast
            if (title == null) title = remote.mediaInfo?.metadata?.getString(MediaMetadata.KEY_TITLE)
        }
    }

    private val progressListener = RemoteMediaClient.ProgressListener { progress, duration ->
        positionMs = progress
        durationMs = duration
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStarted(session: CastSession, sessionId: String) = attach(session)
        override fun onSessionStartFailed(session: CastSession, reason: Int) {
            pending = null
            error = "Connexion à la Chromecast impossible"
        }
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, reason: Int) = detach(session)
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = attach(session)
        override fun onSessionResumeFailed(session: CastSession, reason: Int) = detach(session)
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    private val session: CastSession? get() = castContext.sessionManager.currentCastSession
    private val client: RemoteMediaClient? get() = session?.remoteMediaClient

    init {
        castContext.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
        session?.let(::attach)
    }

    /** Lit sur la Chromecast connectée, ou propose d'en choisir une. */
    fun cast(media: CastMedia) {
        fileRequest++ // annule un fichier encore en préparation
        send(media)
    }

    private fun send(media: CastMedia) {
        error = null
        if (session?.isConnected == true) {
            load(media)
        } else {
            pending = media
            pickerOpen = true
            router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
            refreshDevices()
        }
    }

    /** Fichier téléchargé : la tablette le diffuse elle-même sur le Wi-Fi. */
    fun castFile(media: CastMedia, file: File) {
        val request = ++fileRequest
        thread(name = "cast-subtitles") {
            // Le début du fichier suffit pour lister les pistes
            val subtitles = subtitlesOf(file)
            main.post { if (request == fileRequest) serveFile(media, file, subtitles) }
            // Prépare les textes d'avance : la piste choisie s'affiche sans attendre
            subtitles?.tracks?.text?.firstOrNull()?.let { subtitles.webVtt(it.id) }
        }
    }

    private fun serveFile(media: CastMedia, file: File, subtitles: CastSubtitles?) {
        val url = fileServer.serve(file, castContentType(media.extension), subtitles)
        if (url == null) {
            error = "Connecte la tablette au même Wi-Fi que la Chromecast"
            return
        }
        send(media.copy(url = url, local = true, subtitles = subtitles?.tracks))
    }

    /** Fichier téléchargé s'il existe, sinon adresse du serveur. */
    fun cast(media: CastMedia, file: File?) = if (file != null) castFile(media, file) else cast(media)

    fun connect(route: MediaRouter.RouteInfo) {
        closePicker(keepPending = true)
        router.selectRoute(route)
    }

    fun closePicker(keepPending: Boolean = false) {
        pickerOpen = false
        router.removeCallback(routerCallback)
        if (!keepPending) pending = null
    }

    /** Touches de volume ou boutons de l'écran : monte ou baisse le son de la Chromecast. */
    fun changeVolume(delta: Double) {
        val current = session?.takeIf { it.isConnected } ?: return
        val target = (current.volume + delta).coerceIn(0.0, 1.0)
        runCatching {
            current.setVolume(target)
            volume = target
        }
    }

    fun seekBy(deltaMs: Long) {
        val remote = client ?: return
        seekTo(remote.approximateStreamPosition + deltaMs)
    }

    fun seekTo(targetMs: Long) {
        val remote = client ?: return
        val target = targetMs.coerceIn(0, remote.streamDuration.coerceAtLeast(0))
        remote.seek(MediaSeekOptions.Builder().setPosition(target).build())
        positionMs = target
    }

    /** Affiche une piste de sous-titres, ou les retire avec null. */
    fun selectTextTrack(id: Long?) {
        val remote = client ?: return
        remote.setActiveMediaTracks(if (id == null) longArrayOf() else longArrayOf(id)).setResultCallback { result ->
            if (result.status.isSuccess) activeTextTrack = id else error = "La Chromecast n'a pas pu changer les sous-titres"
        }
    }

    /** Réglages de l'app (taille, couleur, fond) : appliqués aussi à la lecture en cours. */
    fun applySubtitleSettings(updated: SubtitleSettings) {
        if (updated == settings) return
        settings = updated
        if (textTracks.isNotEmpty()) client?.setTextTrackStyle(textStyle())
    }

    private fun textStyle() = TextTrackStyle().apply {
        fontScale = settings.size.scale
        foregroundColor = settings.color.argb.toInt()
        backgroundColor = settings.background.argb.toInt()
        edgeColor = Color.BLACK
        edgeType = if (settings.background == SubtitleBackground.None) TextTrackStyle.EDGE_TYPE_OUTLINE else TextTrackStyle.EDGE_TYPE_NONE
    }

    fun togglePause() {
        client?.togglePlayback()
    }

    fun stop() {
        title = null
        castContext.sessionManager.endCurrentSession(true)
    }

    fun clearError() {
        error = null
    }

    private fun refreshDevices() {
        devices = router.routes.filter { !it.isDefault && it.isEnabled && it.matchesSelector(selector) }
    }

    private fun attach(session: CastSession) {
        connectedTo = session.castDevice?.friendlyName
        runCatching { volume = session.volume }
        session.remoteMediaClient?.let {
            it.unregisterCallback(mediaCallback)
            it.registerCallback(mediaCallback)
            it.removeProgressListener(progressListener)
            it.addProgressListener(progressListener, PROGRESS_INTERVAL_MS)
        }
        pending?.let {
            pending = null
            load(it)
        }
    }

    private fun detach(session: CastSession) {
        fileServer.stop()
        session.remoteMediaClient?.unregisterCallback(mediaCallback)
        session.remoteMediaClient?.removeProgressListener(progressListener)
        positionMs = 0
        durationMs = 0
        connectedTo = null
        local = false
        textTracks = emptyList()
        activeTextTrack = null
        imageSubtitles = 0
        title = null
        playing = false
    }

    private fun load(media: CastMedia) {
        val remote = client ?: return
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, media.title)
            media.subtitle?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            media.image?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val subtitles = media.subtitles?.text.orEmpty()
        val tracks = subtitles.mapIndexed { i, track ->
            MediaTrack.Builder(track.id, MediaTrack.TYPE_TEXT)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setName(subtitleLabel(track, i))
                .setLanguage(shortLanguage(track.language) ?: "fr") // obligatoire pour des sous-titres
                .setContentId(LocalFileServer.subtitleUrl(media.url, track.id))
                .setContentType("text/vtt")
                .build()
        }
        val active = defaultSubtitle(settings.mode, subtitles)
        val info = MediaInfo.Builder(media.url)
            .apply { if (tracks.isNotEmpty()) setMediaTracks(tracks).setTextTrackStyle(textStyle()) }
            .setStreamType(if (media.live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(castContentType(media.extension))
            .setMetadata(metadata)
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(info)
            .setAutoplay(true)
            .apply { if (active != null) setActiveTrackIds(longArrayOf(active.id)) }
            .apply { if (!media.live) setCurrentTime(media.positionMs.coerceAtLeast(0)) }
            .build()
        title = media.title
        live = media.live
        local = media.local
        imageSubtitles = media.subtitles?.images ?: 0
        remote.load(request).setResultCallback { result ->
            if (!result.status.isSuccess) {
                title = null
                error = "La Chromecast n'a pas pu lire cette vidéo (format ou serveur)"
            }
        }
    }

    companion object {
        private const val PROGRESS_INTERVAL_MS = 1_000L

        /** Null si les services Google Cast ne sont pas disponibles. */
        fun create(context: Context): CastController? = runCatching {
            CastController(context.applicationContext, CastContext.getSharedInstance(context.applicationContext))
        }.getOrNull()
    }
}
