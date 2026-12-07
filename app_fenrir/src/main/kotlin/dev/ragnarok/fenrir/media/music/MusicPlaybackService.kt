package dev.ragnarok.fenrir.media.music

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.adapter.future
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Player.MediaItemTransitionReason
import androidx.media3.common.Timeline
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import de.maxr1998.modernpreferences.PreferenceScreen
import dev.ragnarok.fenrir.Constants
import dev.ragnarok.fenrir.Extra
import dev.ragnarok.fenrir.Includes
import dev.ragnarok.fenrir.R
import dev.ragnarok.fenrir.UserAgentTool
import dev.ragnarok.fenrir.domain.IAudioInteractor
import dev.ragnarok.fenrir.domain.InteractorFactory
import dev.ragnarok.fenrir.getParcelableArrayListExtraCompat
import dev.ragnarok.fenrir.longpoll.AppNotificationChannels
import dev.ragnarok.fenrir.model.Audio
import dev.ragnarok.fenrir.module.FenrirNative
import dev.ragnarok.fenrir.nonNullNoEmpty
import dev.ragnarok.fenrir.orZero
import dev.ragnarok.fenrir.picasso.PicassoInstance
import dev.ragnarok.fenrir.settings.Settings
import dev.ragnarok.fenrir.util.CrossfadePolicy
import dev.ragnarok.fenrir.util.DownloadWorkUtils.GetLocalTrackLink
import dev.ragnarok.fenrir.util.DownloadWorkUtils.TrackIsDownloaded
import dev.ragnarok.fenrir.util.Logger
import dev.ragnarok.fenrir.util.MissingTrackNotifier
import dev.ragnarok.fenrir.util.PersistentShuffle
import dev.ragnarok.fenrir.util.PlaybackTrace
import dev.ragnarok.fenrir.util.TransparentCacheWorker
import dev.ragnarok.fenrir.util.MyMusicPolicy
import dev.ragnarok.fenrir.util.UnifiedPlaylist
import dev.ragnarok.fenrir.util.Utils
import dev.ragnarok.fenrir.util.coroutines.CancelableJob
import dev.ragnarok.fenrir.util.coroutines.CoroutinesUtils.andThen
import dev.ragnarok.fenrir.util.coroutines.CoroutinesUtils.delayTaskFlow
import dev.ragnarok.fenrir.util.coroutines.CoroutinesUtils.hiddenIO
import dev.ragnarok.fenrir.util.coroutines.CoroutinesUtils.toMain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.random.Random

@OptIn(UnstableApi::class)
class MusicPlaybackService : MediaSessionService() {
    private val mBinder: IBinder = ServiceStub(this)

    private var onceCloseMiniPlayer = false
    private var mAnyActivityInForeground = false
    private lateinit var mediaSession: MediaSession
    private lateinit var musicPlayer: MusicPlayer
    private lateinit var customCommands: List<CommandButton>
    private var shutdownDelayedDisposable = CancelableJob()
    private val mainHandler = Handler(Looper.getMainLooper())

    // FENRIR-CI: держим сервис в foreground и на паузе, пока не истечёт «время жизни плеера»
    // (или бесконечно). Иначе Media3 через ≤10 мин снимает foreground, и система убивает
    // процесс вместе с плеером в шторке. На паузе это бесплатно для батареи: wake lock
    // ExoPlayer отпущен, CPU не используется — просто процесс не выгружается.
    private var hasBeenPlaying = false
    private var stopRequested = false

    internal fun shouldKeepForeground(): Boolean {
        if (stopRequested || musicPlayer.exoplayer.mediaItemCount <= 0) {
            return false
        }
        val delay = Settings.get().main().musicLifecycle
        return hasBeenPlaying || delay < 0
    }

    internal fun stopPlaybackService(reason: String = "unspecified") {
        PlaybackTrace.event(this, "service_stop", "reason" to reason,
            "items" to musicPlayer.exoplayer.mediaItemCount,
            "lifecycleMs" to Settings.get().main().musicLifecycle)
        stopRequested = true
        shutdownDelayedDisposable.cancel()
        pauseAllPlayersAndStopSelf()
    }

    internal fun onPlaybackStarted() {
        hasBeenPlaying = true
        stopRequested = false
        shutdownDelayedDisposable.cancel()
    }

    private fun promoteNotificationInForeground(
        session: MediaSession,
        mediaNotification: MediaNotification
    ) {
        try {
            mediaNotification.notification.extras.putParcelable(
                Notification.EXTRA_MEDIA_SESSION,
                session.platformToken
            )
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                mediaNotification.notificationId,
                mediaNotification.notification,
                type
            )
            PlaybackTrace.event(this, "fgs_keep_notification", "id" to mediaNotification.notificationId)
        } catch (e: Throwable) {
            PlaybackTrace.event(this, "fgs_keep_failed", "error" to e.javaClass.simpleName)
        }
    }

    override fun onUpdateNotificationAsync(
        session: MediaSession,
        startInForegroundRequired: Boolean
    ): ListenableFuture<Void?> = super.onUpdateNotificationAsync(
        session,
        startInForegroundRequired || shouldKeepForeground()
    )

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Смахнули из «недавних» на паузе — плеер живёт до истечения таймера.
        val keep = shouldKeepForeground()
        PlaybackTrace.event(this, "task_removed", "keepForeground" to keep)
        if (keep) {
            return
        }
        super.onTaskRemoved(rootIntent)
    }

    // FENRIR-CI: метка активной очереди. "myaudio_<accountId>", когда играет «Моя музыка»
    // этого аккаунта; null для любых других запусков (openFile/open/чужой плейлист).
    // По ней живая дозапись офлайна понимает, что играет именно та очередь, и не лезет в чужую.
    internal var currentQueueId: String? = null

    private val MONO_SCHEDULER =
        CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher())

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession =
        mediaSession

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        if (Constants.IS_DEBUG) Logger.d(TAG, "Service bound, intent = $intent")
        mAnyActivityInForeground = false
        return mBinder
    }

    internal fun trunkBitmap(bitmap: Bitmap, maxResolution: Int): Bitmap {
        if (maxResolution < 0 || bitmap.width <= 0 || bitmap.height <= 0 || bitmap.width <= maxResolution && bitmap.height <= maxResolution) {
            return bitmap
        }
        var mWidth = bitmap.width
        var mHeight = bitmap.height
        val mCo = mHeight.coerceAtMost(mWidth).toFloat() / mHeight.coerceAtLeast(mWidth)
        if (mWidth > mHeight) {
            mWidth = maxResolution
            mHeight = (maxResolution * mCo).toInt()
        } else {
            mHeight = maxResolution
            mWidth = (maxResolution * mCo).toInt()
        }
        if (mWidth <= 0 || mHeight <= 0) {
            return bitmap
        }
        val tmp = bitmap.scale(mWidth, mHeight)
        bitmap.recycle()
        return tmp
    }

    override fun onUnbind(intent: Intent): Boolean {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Service unbound")
        if (musicPlayer.isPlaying || mAnyActivityInForeground) {
            Logger.d(
                TAG,
                "onUnbind, mIsSupposedToBePlaying || mPausedByTransientLossOfFocus || isPreparing()"
            )
            return true
        }
        // FENRIR-CI: раньше здесь сервис убивался сразу, как только закрывалась активити
        // при плеере на паузе — отсюда «мгновенно исчезающий» плеер в шторке. Теперь
        // его жизнь определяет только таймер scheduleDelayedShutdown (настройка).
        Logger.d(TAG, "onUnbind, keep service until lifetime timer")
        return true
    }

    override fun onRebind(intent: Intent) {
        super.onRebind(intent)
        mAnyActivityInForeground = false
    }

    @SuppressLint("WrongConstant")
    override fun onCreate() {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Creating service")
        super.onCreate()
        liveServiceRef = WeakReference(this)

        musicPlayer = MusicPlayer(this)
        mediaSession =
            MediaSession.Builder(application, musicPlayer.exoplayer)
                .setId(resources.getString(R.string.app_name))
                .setSessionActivity(NotificationHelper.getAudioPlayerPendingIntent(this))
                .setCallback(object : MediaSession.Callback {
                    override fun onConnect(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo
                    ): MediaSession.ConnectionResult {
                        val sessionCommands =
                            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                                .add(SessionCommand(CUSTOM_COMMAND_CLOSE, Bundle.EMPTY))
                                .add(SessionCommand(CUSTOM_COMMAND_DISABLE_REPEAT, Bundle.EMPTY))
                                .add(SessionCommand(CUSTOM_COMMAND_REPEAT_MODE_ONCE, Bundle.EMPTY))
                                .add(SessionCommand(CUSTOM_COMMAND_REPEAT_MODE_ALL, Bundle.EMPTY))
                                .build()
                        return MediaSession.ConnectionResult.accept(
                            sessionCommands,
                            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                        )
                    }

                    override fun onCustomCommand(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo,
                        customCommand: SessionCommand,
                        args: Bundle
                    ): ListenableFuture<SessionResult> {
                        return when (customCommand.customAction) {
                            CUSTOM_COMMAND_CLOSE -> {
                                stopPlaybackService("custom_close")
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }

                            CUSTOM_COMMAND_DISABLE_REPEAT -> {
                                repeatMode = Player.REPEAT_MODE_OFF
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }

                            CUSTOM_COMMAND_REPEAT_MODE_ONCE -> {
                                repeatMode = Player.REPEAT_MODE_ONE
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }

                            CUSTOM_COMMAND_REPEAT_MODE_ALL -> {
                                repeatMode = Player.REPEAT_MODE_ALL
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }

                            else -> super.onCustomCommand(session, controller, customCommand, args)
                        }
                    }

                    // FENRIR-CI: «возобновление по кнопке гарнитуры». Media3 зовёт это, когда
                    // пришёл Play (MediaButtonReceiver поднял сервис), а очередь плеера пуста:
                    // плеер закрыли в шторке, процесс выгружен или телефон перезагружен.
                    // Поднимаем последнюю сохранённую очередь с той же позиции.
                    override fun onPlaybackResumption(
                        mediaSession: MediaSession,
                        controller: MediaSession.ControllerInfo,
                        isForPlayback: Boolean
                    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                        PlaybackResumeStore.loadAsync(this@MusicPlaybackService) { snapshot ->
                            if (snapshot == null) {
                                result.setException(UnsupportedOperationException("No saved queue"))
                            } else {
                                try {
                                    result.set(prepareResumption(snapshot, isForPlayback))
                                } catch (e: Throwable) {
                                    result.setException(e)
                                }
                            }
                        }
                        return result
                    }
                })
                .setBitmapLoader(CacheBitmapLoader(object : BitmapLoader {
                    private val limit by lazy { MediaSession.getBitmapDimensionLimit(this@MusicPlaybackService) }
                    override fun supportsMimeType(p0: String): Boolean {
                        return true
                    }

                    override fun decodeBitmap(p0: ByteArray): ListenableFuture<Bitmap> {
                        return MONO_SCHEDULER.future {
                            try {
                                trunkBitmap(
                                    BitmapFactory.decodeByteArray(
                                        p0,
                                        0,
                                        p0.size,
                                        BitmapFactory.Options().apply {
                                            outConfig = Bitmap.Config.ARGB_8888
                                            inMutable = true
                                        }), limit
                                )
                            } catch (_: Exception) {
                                BitmapFactory.decodeResource(
                                    resources, R.drawable.generic_audio_nowplaying_service
                                )
                            }
                        }
                    }

                    override fun loadBitmap(p0: Uri): ListenableFuture<Bitmap> {
                        return MONO_SCHEDULER.future {
                            if (p0.toString() == "file://null") {
                                BitmapFactory.decodeResource(
                                    resources, R.drawable.generic_audio_nowplaying_service
                                )
                            } else {
                                try {
                                    trunkBitmap(
                                        PicassoInstance.with().load(p0).get()?.copy(
                                            Bitmap.Config.ARGB_8888,
                                            true
                                        ) ?: BitmapFactory.decodeResource(
                                            resources, R.drawable.generic_audio_nowplaying_service
                                        ), limit
                                    )
                                } catch (_: Exception) {
                                    BitmapFactory.decodeResource(
                                        resources, R.drawable.generic_audio_nowplaying_service
                                    )
                                }
                            }
                        }
                    }

                }))
                .build()

        val baseProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelName(R.string.audio_channel)
            .setChannelId(AppNotificationChannels.AUDIO_CHANNEL_ID)
            .setNotificationId(
                NotificationHelper.FENRIR_MUSIC_SERVICE
            ).build().apply {
                setSmallIcon(R.drawable.song)
            }
        setMediaNotificationProvider(object : MediaNotification.Provider by baseProvider {
            override fun createNotification(
                session: MediaSession,
                mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback
            ): MediaNotification {
                val wrappedCallback = MediaNotification.Provider.Callback { updated ->
                    mainHandler.post {
                        if (shouldKeepForeground() && !musicPlayer.isPlaying) {
                            // MediaNotificationManager.onNotificationUpdated bypasses
                            // onUpdateNotificationAsync and stops foreground after 10 min pause.
                            promoteNotificationInForeground(session, updated)
                        } else {
                            onNotificationChangedCallback.onNotificationChanged(updated)
                        }
                    }
                }
                return baseProvider.createNotification(
                    session,
                    mediaButtonPreferences,
                    actionFactory,
                    wrappedCallback
                )
            }
        })
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                PlaybackTrace.event(this@MusicPlaybackService, "fgs_not_allowed",
                    "items" to musicPlayer.exoplayer.mediaItemCount,
                    "lifecycleMs" to Settings.get().main().musicLifecycle)
            }
        })
        addSession(mediaSession)

        customCommands =
            listOf(
                CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                    .setCustomIconResId(R.drawable.close)
                    .setDisplayName(getString(R.string.close))
                    .setSessionCommand(SessionCommand(CUSTOM_COMMAND_CLOSE, Bundle.EMPTY))
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_OFF)
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setSessionCommand(SessionCommand(CUSTOM_COMMAND_REPEAT_MODE_ALL, Bundle.EMPTY))
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_ALL)
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setSessionCommand(
                        SessionCommand(
                            CUSTOM_COMMAND_REPEAT_MODE_ONCE,
                            Bundle.EMPTY
                        )
                    )
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_ONE)
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setSessionCommand(SessionCommand(CUSTOM_COMMAND_DISABLE_REPEAT, Bundle.EMPTY))
                    .build()
            )

        refreshMediaButtonCustomLayout()
        notifyChange(META_CHANGED)
        scheduleDelayedShutdown()
    }

    override fun onDestroy() {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Destroying service")
        PlaybackTrace.event(this, "service_destroy",
            "stopRequested" to stopRequested,
            "hasBeenPlaying" to hasBeenPlaying,
            "items" to musicPlayer.exoplayer.mediaItemCount,
            "lifecycleMs" to Settings.get().main().musicLifecycle)
        shutdownDelayedDisposable.cancel()
        saveResumeState()
        if (liveServiceRef?.get() === this) {
            liveServiceRef = null
        }
        mediaSession.release()
        musicPlayer.release()
        super.onDestroy()
    }

    // FENRIR-CI: восстановление очереди по кнопке гарнитуры (см. onPlaybackResumption).
    // isForPlayback=false — это только запрос метаданных (карточка «возобновить» в System UI):
    // отдаём один текущий трек без побочных эффектов.
    internal fun prepareResumption(
        snapshot: PlaybackResumeStore.Snapshot,
        isForPlayback: Boolean
    ): MediaSession.MediaItemsWithStartPosition {
        synchronized(this) {
            if (!isForPlayback) {
                return MediaSession.MediaItemsWithStartPosition(
                    listOf(musicPlayer.makeMediaItem(snapshot.audios[snapshot.index])),
                    0,
                    snapshot.positionMs
                )
            }
            if (Constants.IS_DEBUG) Logger.d(
                TAG,
                "Resuming saved queue: ${snapshot.audios.size} tracks, index ${snapshot.index}"
            )
            currentQueueId = snapshot.queueId
            stopRequested = false
            val restored = if (snapshot.queueId != null) snapshot.audios.distinctBy(PersistentShuffle::keyOf) else snapshot.audios
            val selectedKey = PersistentShuffle.keyOf(snapshot.audios[snapshot.index])
            val index = restored.indexOfFirst { PersistentShuffle.keyOf(it) == selectedKey }.coerceAtLeast(0)
            RestoredUrlRefresher.reset(restored)
            musicPlayer.beginExternalRestore(restored)
            val items = ArrayList<MediaItem>(restored.size)
            for (audio in restored) items.add(musicPlayer.makeMediaItem(audio))
            refreshMediaButtonCustomLayout()
            return MediaSession.MediaItemsWithStartPosition(items, index, snapshot.positionMs)
        }
    }

    // FENRIR-CI: очередь в порядке media item'ов ExoPlayer (не в порядке шафла) — так
    // сохранённый индекс однозначно указывает на трек.
    internal fun saveResumeQueue() {
        val player = musicPlayer.exoplayer
        val count = player.mediaItemCount
        if (count <= 0) {
            return
        }
        val audios = ArrayList<Audio>(count)
        for (i in 0 until count) {
            val audio = player.getMediaItemAt(i).localConfiguration?.tag as? Audio ?: return
            audios.add(audio)
        }
        PlaybackResumeStore.saveQueue(this, audios, currentQueueId)
    }

    internal fun saveResumeState() {
        val player = musicPlayer.exoplayer
        if (player.mediaItemCount <= 0) {
            return
        }
        val position = player.currentPosition
        PlaybackResumeStore.saveState(
            this,
            player.currentMediaItemIndex,
            if (position == C.TIME_UNSET) 0 else position,
            musicPlayer.currentAudio,
            currentQueueId
        )
    }

    internal fun scheduleDelayedShutdown() {
        val configuredDelay = Settings.get().main().musicLifecycle
        var delay = configuredDelay
        shutdownDelayedDisposable.cancel()
        if (stopRequested) {
            return
        }
        if (delay < 0) {
            // «Бесконечно»: не гасим плеер с очередью; пустой сервис всё равно закрываем.
            if (musicPlayer.exoplayer.mediaItemCount > 0) {
                PlaybackTrace.event(this, "shutdown_scheduled", "delayMs" to -1,
                    "items" to musicPlayer.exoplayer.mediaItemCount,
                    "lifecycleMs" to configuredDelay)
                return
            }
            delay = Constants.AUDIO_PLAYER_SERVICE_IDLE
        }
        if (Constants.IS_DEBUG) Log.v(TAG, "Scheduling shutdown in $delay ms")
        PlaybackTrace.event(this, "shutdown_scheduled", "delayMs" to delay,
            "items" to musicPlayer.exoplayer.mediaItemCount,
            "lifecycleMs" to configuredDelay)
        shutdownDelayedDisposable.set(
            delayTaskFlow(delay.toLong())
                .toMain { stopPlaybackService("lifetime_timer") })
    }

    internal fun notifyChange(what: String) {
        if (Constants.IS_DEBUG) Logger.d(TAG, "notifyChange: what = $what")
        MusicPlaybackController.publishFromServiceState(what)
    }

    /**
     * FENRIR-CI: трек удалён/заблокирован на VK, и локальной копии не нашлось
     * (плеер играет заглушку audio_error.ogg) — показываем ЕДИНОЕ уведомление
     * «отсутствует локальная копия недоступного онлайн файла» с ожидаемым именем
     * файла — тот же текст, что при прозрачном кэшировании и ночной синхронизации
     * (см. MissingTrackNotifier).
     */
    internal fun notifyTrackUnavailable(audio: Audio) {
        MissingTrackNotifier.show(this, audio)
    }

    internal fun getRepeatCommand() =
        when (musicPlayer.repeatMode) {
            Player.REPEAT_MODE_OFF -> customCommands[1]
            Player.REPEAT_MODE_ALL -> customCommands[2]
            Player.REPEAT_MODE_ONE -> customCommands[3]
            else -> throw IllegalArgumentException()
        }

    internal fun refreshMediaButtonCustomLayout() {
        mediaSession.setCustomLayout(
            ImmutableList.of(
                customCommands[0],
                getRepeatCommand()
            )
        )
    }

    internal fun switchMediaSessionPlayer(player: Player) {
        if (mediaSession.player !== player) {
            mediaSession.setPlayer(player)
            refreshMediaButtonCustomLayout()
        }
    }

    internal val audioSessionId: Int
        get() {
            synchronized(this) { return musicPlayer.lastAudioSessionId }
        }

    internal var shuffleMode: Boolean
        get() = musicPlayer.shuffleMode
        set(shuffleMode) {
            synchronized(this) {
                if (musicPlayer.shuffleMode == shuffleMode) {
                    return
                }
                musicPlayer.shuffleMode = shuffleMode
                notifyChange(SHUFFLE_MODE_CHANGED)
                refreshMediaButtonCustomLayout()
                PreferenceScreen.getPreferences(this).edit(true) {
                    putBoolean(
                        PREFS_SHUFFLE,
                        shuffleMode
                    )
                }
            }
        }

    internal var repeatMode: Int
        get() = musicPlayer.repeatMode
        set(repeatMode) {
            synchronized(this) {
                musicPlayer.repeatMode = repeatMode
                notifyChange(REPEAT_MODE_CHANGED)
                refreshMediaButtonCustomLayout()
                PreferenceScreen.getPreferences(this).edit(true) {
                    putInt(
                        PREFS_REPEAT,
                        repeatMode
                    )
                }
            }
        }

    /**
     * {@inheritDoc}
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ret = super.onStartCommand(intent, flags, startId)
        if (Constants.IS_DEBUG) Logger.d(TAG, "Got new intent $intent, startId = $startId")

        handleCommandIntent(intent)
        return ret
    }

    internal fun handleCommandIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (Constants.IS_DEBUG) Logger.d(
            TAG,
            "handleCommandIntent: action = $action"
        )
        if (ACTION_SYNC_PLAYLIST == action) {
            val audios = consumePendingSync()
            val queueId = consumePendingSyncQueueId()
            if (audios != null && queueId != null) syncCurrentQueue(audios, queueId)
            return
        }
        if (ACTION_APPEND_PLAYLIST == action) {
            // FENRIR-CI: живая дозапись офлайн-треков в уже играющую очередь «Моей музыки».
            val appendAudios = consumePendingAppend()
            val appendQueueId = consumePendingAppendQueueId()
            if (appendAudios.nonNullNoEmpty() && appendQueueId != null) {
                appendToCurrentQueue(appendAudios, appendQueueId)
            }
            return
        }
        if (ACTION_PLAYLIST == action) {
            // FENRIR-CI: полную очередь берём из in-process холдера (без лимита Binder ~1MB),
            // из Intent — только позиция. Fallback на Extra.AUDIOS оставлен для совместимости.
            val audios: List<Audio>? =
                consumePendingQueue() ?: intent.getParcelableArrayListExtraCompat(Extra.AUDIOS)
            val position = intent.getIntExtra(Extra.POSITION, 0)
            // FENRIR-CI: метка очереди, с которой стартует этот плейлист.
            val queueId = consumePendingQueueId()
            val startPositionMs = consumePendingPositionMs().coerceAtLeast(0L)
            val resumeIfSame = intent.getBooleanExtra(EXTRA_RESUME_IF_SAME, false)
            if (resumeIfSame && queueId != null && currentQueueId == queueId &&
                musicPlayer.exoplayer.mediaItemCount > 0
            ) {
                if (!musicPlayer.isPlaying) {
                    musicPlayer.play()
                }
                return
            }
            if (audios.nonNullNoEmpty()) {
                val repeatMode = PreferenceScreen.getPreferences(this)
                    .getInt(PREFS_REPEAT, Player.REPEAT_MODE_OFF)
                val shuffleMode = PreferenceScreen.getPreferences(this)
                    .getBoolean(PREFS_SHUFFLE, false)
                var changed = false
                if (musicPlayer.repeatMode != repeatMode) {
                    musicPlayer.repeatMode = repeatMode
                    notifyChange(REPEAT_MODE_CHANGED)
                    refreshMediaButtonCustomLayout()
                    changed = true
                }
                currentQueueId = queueId
                val unique = if (queueId != null) audios.distinctBy(PersistentShuffle::keyOf) else audios
                val selected = audios.getOrNull(position)?.let(PersistentShuffle::keyOf)
                val selectedIndex = unique.indexOfFirst { PersistentShuffle.keyOf(it) == selected }.coerceAtLeast(0)
                musicPlayer.setSources(unique, selectedIndex, startPositionMs)
                musicPlayer.playAt(selectedIndex, startPositionMs = startPositionMs)
                if (musicPlayer.shuffleMode != shuffleMode) {
                    musicPlayer.shuffleMode = shuffleMode
                    notifyChange(SHUFFLE_MODE_CHANGED)
                    if (!changed) {
                        refreshMediaButtonCustomLayout()
                    }
                }
            }
        }
    }

    internal fun doNotDestroyWhenActivityRecreated() {
        synchronized(this) {
            mAnyActivityInForeground = true
        }
    }

    internal class MusicPlayer(service: MusicPlaybackService) {
        val mService: WeakReference<MusicPlaybackService> = WeakReference(service)
        private val musicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        private fun buildExoPlayer(context: Context, handleAudioFocus: Boolean): ExoPlayer {
            val renderersFactory = DefaultRenderersFactory(context)
                .setExtensionRendererMode(
                    when (Settings.get().main().fFmpegPlugin) {
                        0 -> EXTENSION_RENDERER_MODE_OFF
                        1 -> EXTENSION_RENDERER_MODE_ON
                        2 -> EXTENSION_RENDERER_MODE_PREFER
                        else -> EXTENSION_RENDERER_MODE_OFF
                    }
                )
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                    1_500,
                    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            return ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(FenrirMediaSourceFactory())
                .setLoadControl(loadControl)
                .setAudioAttributes(musicAudioAttributes, handleAudioFocus)
                .setHandleAudioBecomingNoisy(handleAudioFocus)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        }

        private val deckA: ExoPlayer = buildExoPlayer(service, handleAudioFocus = true)
        private val deckB: ExoPlayer = buildExoPlayer(service, handleAudioFocus = false)
        var exoplayer: ExoPlayer = deckA
            private set
        private var auxPlayer: ExoPlayer = deckB

        private var preloadedIndex: Int = C.INDEX_UNSET
        private var preloadedTrackKey: String? = null
        private var preloadedReady: Boolean = false
        private var fadingOutPlayer: ExoPlayer? = null
        private var crossfadeStartElapsedMs: Long = 0L
        private var crossfadeActiveMs: Long = 0L
        private var crossfadeSuppressedForCurrentTrack: Boolean = false

        private val cancelableJob = CancelableJob()
        private val audioInteractor: IAudioInteractor = InteractorFactory.createAudioInteractor()
        var isPreparing = false
            private set
        var isPrepared = false
            private set
        var isPlaying = false
            private set
        var lastAudioSessionId = C.AUDIO_SESSION_ID_UNSET

        private var errorsCount = 0
        private var hasErrorPlayback = false
        private val rejectedLocalCopies = HashSet<String>()
        private val deferredTracks = HashSet<String>()
        private var errorTrackKey: String? = null

        // FENRIR-CI: шафл восстановленной очереди включаем после того, как Media3 выставит
        // media item'ы (см. beginExternalRestore / onTimelineChanged).
        private var pendingRestoreShuffle = false

        // FENRIR-CI: полная текущая очередь для построения персистентного шафл-порядка.
        private var currentQueue: List<Audio> = emptyList()
        val factory = Utils.getExoPlayerFactory(
            UserAgentTool.USER_AGENT_CURRENT_ACCOUNT,
            Includes.proxySettings.activeProxy
        )
        val factoryLocal =
            DefaultDataSource.Factory(service)

        // FENRIR-CI: ExoPlayer строит источники через эту фабрику и тогда, когда очередь
        // выставляет не Fenrir, а сама Media3 (onPlaybackResumption, replaceMediaItem):
        // для item'ов с тегом Audio — та же логика, что и при обычном запуске (UA, прокси,
        // локальные копии, HLS); для чужих item'ов — стандартная фабрика.
        private inner class FenrirMediaSourceFactory : MediaSource.Factory {
            private val fallback by lazy { DefaultMediaSourceFactory(factory) }

            override fun setDrmSessionManagerProvider(
                drmSessionManagerProvider: DrmSessionManagerProvider
            ): MediaSource.Factory {
                fallback.setDrmSessionManagerProvider(drmSessionManagerProvider)
                return this
            }

            override fun setLoadErrorHandlingPolicy(
                loadErrorHandlingPolicy: LoadErrorHandlingPolicy
            ): MediaSource.Factory {
                fallback.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                return this
            }

            override fun getSupportedTypes(): IntArray = fallback.supportedTypes

            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val audio = mediaItem.localConfiguration?.tag as? Audio
                    ?: return fallback.createMediaSource(mediaItem)
                return buildMediaSource(mediaItem, audio)
            }
        }

        internal fun makeMediaSource(audio: Audio): MediaSource =
            buildMediaSource(makeMediaItem(audio), audio)

        internal fun makeMediaItem(audio: Audio): MediaItem {
            // A playback URI must not mutate the shared Audio in the UI/cache.
            var localPlaybackUrl: String? = null
            if (!audio.isLocal && !audio.isLocalServer &&
                PersistentShuffle.keyOf(audio) !in rejectedLocalCopies && TrackIsDownloaded(audio) == 1) {
                // FENRIR-CI: локальную копию используем только если файл реально существует;
                // иначе (файл удалён мимо приложения) откатываемся на онлайн-ссылку.
                val localLink = GetLocalTrackLink(audio)
                val localPath = localLink?.toUri()?.path
                val localFileCandidate = if (!localPath.isNullOrEmpty()) File(localPath) else null
                if (localFileCandidate != null && localFileCandidate.isFile &&
                    localFileCandidate.length() >= MIN_VALID_AUDIO_BYTES
                ) {
                    localPlaybackUrl = localLink
                }
            }
            var res: String? = localPlaybackUrl ?: audio.url
            if (!audio.isLocal && PersistentShuffle.keyOf(audio) in rejectedLocalCopies &&
                (res?.startsWith("file:") == true || res?.startsWith("content:") == true)) res = null
            if (res?.contains("audio_api_unavailable") == true) {
                res = null
            }
            if (res.isNullOrEmpty() && !audio.isLocal && !audio.isLocalServer &&
                PersistentShuffle.keyOf(audio) !in rejectedLocalCopies) {
                // FENRIR-CI (Этап 3, доводка): трек удалён/заблокирован на VK и не скачан в папку B —
                // ищем локальную копию по artist+title среди файлов папок A/B (работает и в
                // отдельных VK-плейлистах, не только в «Моей музыке», см. UnifiedPlaylist).
                val fallback = UnifiedPlaylist.findLocalFallback(audio)
                val fallbackUrl = fallback?.url
                if (!fallbackUrl.isNullOrEmpty()) {
                    val fallbackPath = fallbackUrl.toUri().path
                    val fallbackFile = if (!fallbackPath.isNullOrEmpty()) File(fallbackPath) else null
                    if (fallbackFile == null || !fallbackUrl.startsWith("file://") ||
                        (fallbackFile.isFile && fallbackFile.length() >= MIN_VALID_AUDIO_BYTES)
                    ) {
                        res = fallbackUrl
                    }
                }
            }
            val url = if (res.isNullOrEmpty() && !audio.isLocal && !audio.isLocalServer
                && RestoredUrlRefresher.isStale(audio)
            ) {
                // FENRIR-CI: трек из восстановленной очереди без ссылки — ссылку получим
                // при загрузке (ResolvingDataSource), а не сразу заглушку «недоступен».
                RestoredUrlRefresher.placeholderUri(audio)
            } else {
                Utils.firstNonEmptyString(
                    res,
                    "file:///android_asset/audio_error.ogg"
                ) ?: "file:///android_asset/audio_error.ogg"
            }
            val localFile = if (url.startsWith("file://")) url.toUri().path?.let(::File) else null
            mService.get()?.let { ctx ->
                PlaybackTrace.event(ctx, "media_source", "track" to PlaybackTrace.audio(audio),
                    "recording" to PlaybackTrace.recording(audio),
                    "kind" to when {
                        url.contains("audio_error.ogg") -> "unavailable_asset"
                        RestoredUrlRefresher.isPlaceholder(url) -> "restore_placeholder"
                        url.startsWith("file://") -> "file"
                        url.startsWith("content://") -> "content"
                        url.contains(".m3u8", ignoreCase = true) -> "hls"
                        else -> "network"
                    }, "uriToken" to PlaybackTrace.token(url),
                    "fileBytes" to localFile?.length(), "fileExists" to localFile?.isFile,
                    "expectedMs" to audio.duration.toLong() * 1000)
            }
            return MediaItem.Builder().setUri(url).setMediaId("${audio.id}_${audio.ownerId}")
                    .setTag(audio)
                    .setMediaMetadata(
                        MediaMetadata.Builder().setTitle(audio.title).setArtist(audio.artist)
                            .setAlbumTitle(audio.album_title)
                            .setArtworkUri(
                                Utils.firstNonEmptyString(
                                    audio.thumb_image_big,
                                    audio.thumb_image_very_big,
                                    audio.thumb_image_little
                                )?.toUri() ?: "file://null".toUri()
                            )
                            .build()
                    )
                    .build()
        }

        internal fun buildMediaSource(mediaItem: MediaItem, audio: Audio): MediaSource {
            val url = mediaItem.localConfiguration?.uri?.toString()
            if (url?.contains(".m3u8", ignoreCase = true) != true
                && (url?.contains("file://") == true || url?.contains("content://") == true)
            ) {
                return ProgressiveMediaSource.Factory(factoryLocal)
                    .createMediaSource(mediaItem)
            }
            val upstream: DataSource.Factory =
                if (url != null && url.startsWith("http") && RestoredUrlRefresher.isStale(audio)) {
                    restoringDataSourceFactory(audio, url)
                } else {
                    factory
                }
            return if (url?.contains(".m3u8", ignoreCase = true) == true)
                HlsMediaSource.Factory(upstream)
                    .createMediaSource(mediaItem)
            else {
                ProgressiveMediaSource.Factory(upstream).createMediaSource(mediaItem)
            }
        }

        // FENRIR-CI: подменяет протухшую ссылку восстановленного трека на свежую прямо перед
        // загрузкой (поток загрузчика ExoPlayer, блокирующий запрос допустим). Если тип
        // потока поменялся (mp3 <-> HLS) или ссылки нет — бросаем IOException, и onPlayerError
        // пересоберёт media item с уже обновлённой ссылкой (tryRebuildRestoredItem).
        private fun restoringDataSourceFactory(audio: Audio, builtUrl: String): DataSource.Factory =
            ResolvingDataSource.Factory(factory, object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    if (dataSpec.uri.toString() != builtUrl) {
                        return dataSpec
                    }
                    RestoredUrlRefresher.refreshBlocking(audio)
                    val fresh = RestoredUrlRefresher.freshUrl(audio)
                    if (fresh == null) {
                        if (RestoredUrlRefresher.isPlaceholder(builtUrl)) {
                            throw IOException("Restored track has no url")
                        }
                        return dataSpec
                    }
                    if (fresh == builtUrl) {
                        return dataSpec
                    }
                    if (fresh.contains(".m3u8", ignoreCase = true) != builtUrl.contains(".m3u8", ignoreCase = true)) {
                        throw IOException("Restored track stream type changed")
                    }
                    return dataSpec.withUri(fresh.toUri())
                }
            })

        // FENRIR-CI: см. restoringDataSourceFactory. Один раз на трек.
        private fun tryRebuildRestoredItem(): Boolean {
            val index = exoplayer.currentMediaItemIndex
            val item = exoplayer.currentMediaItem ?: return false
            val audio = item.localConfiguration?.tag as? Audio ?: return false
            if (index == C.INDEX_UNSET || !RestoredUrlRefresher.takeRebuildCandidate(audio)) {
                return false
            }
            val rebuilt = makeMediaItem(audio)
            if (rebuilt.localConfiguration?.uri == item.localConfiguration?.uri) {
                return false
            }
            val position = exoplayer.currentPosition
            exoplayer.replaceMediaItem(index, rebuilt)
            if (exoplayer.shuffleModeEnabled) {
                applyPersistentShuffleOrder()
            }
            exoplayer.prepare()
            exoplayer.seekTo(index, if (position == C.TIME_UNSET) 0 else position)
            exoplayer.play()
            return true
        }

        // FENRIR-CI: синхронизирует внутреннее состояние перед тем, как Media3 сама выставит
        // восстановленную очередь (onPlaybackResumption -> setMediaItems -> play).
        fun beginExternalRestore(audios: List<Audio>) {
            val service = mService.get() ?: return
            cancelPreloadAndCrossfade("external_restore")
            crossfadeSuppressedForCurrentTrack = false
            errorsCount = 0
            hasErrorPlayback = false
            isPreparing = true
            isPrepared = false
            currentQueue = ArrayList(audios)
            val prefs = PreferenceScreen.getPreferences(service)
            exoplayer.repeatMode = prefs.getInt(PREFS_REPEAT, Player.REPEAT_MODE_OFF)
            pendingRestoreShuffle = prefs.getBoolean(PREFS_SHUFFLE, false)
            exoplayer.shuffleModeEnabled = false
            exoplayer.setAudioAttributes(musicAudioAttributes, true)
            exoplayer.setHandleAudioBecomingNoisy(true)
        }

        fun setSources(audios: List<Audio>, startIndex: Int = 0, startPositionMs: Long = 0L) {
            // FENRIR-CI: новая очередь из приложения — свежие ссылки, восстановление не нужно.
            // Cache snapshots can contain expired VK URLs too, not just resumed queues.
            cancelPreloadAndCrossfade("set_sources")
            crossfadeSuppressedForCurrentTrack = false
            RestoredUrlRefresher.reset(audios)
            deferredTracks.clear()
            errorTrackKey = null
            pendingRestoreShuffle = false
            errorsCount = 0
            hasErrorPlayback = false
            isPreparing = true
            currentQueue = ArrayList(audios) // FENRIR-CI: запоминаем полную очередь для шафла
            val sources = ArrayList<MediaSource>(audios.size)
            for (i in audios) {
                sources.add(makeMediaSource(i))
            }
            val clampedIndex = startIndex.coerceIn(0, (audios.size - 1).coerceAtLeast(0))
            val clampedPos = startPositionMs.coerceAtLeast(0L)
            trace("set_sources", "size" to audios.size, "startIndex" to clampedIndex, "startMs" to clampedPos)
            exoplayer.setMediaSources(sources, clampedIndex, clampedPos)
            // FENRIR-CI: если шафл уже включён — переустанавливаем перестановку так, чтобы
            // ещё не прозвучавшие в текущем проходе треки шли первыми (см. PersistentShuffle).
            if (exoplayer.shuffleModeEnabled) {
                applyPersistentShuffleOrder()
            }
            exoplayer.prepare()
            exoplayer.setAudioAttributes(musicAudioAttributes, true)
            exoplayer.setHandleAudioBecomingNoisy(true)
        }

        // FENRIR-CI: строит и применяет персистентную шафл-перестановку по всей текущей очереди.
        private fun applyPersistentShuffleOrder() {
            val ctx = mService.get() ?: return
            val q = currentQueue
            if (q.isEmpty() || exoplayer.mediaItemCount != q.size) {
                trace("shuffle_build_skipped", "queueSize" to q.size)
                return
            }
            val order = PersistentShuffle.buildOrder(ctx, ctx.currentQueueId, q,
                exoplayer.currentMediaItemIndex, deferredTracks)
            if (order.size == exoplayer.mediaItemCount) {
                exoplayer.setShuffleOrder(MusicShuffleOrder(order, System.nanoTime()))
                val build = ++orderGeneration
                order.toList().chunked(80).forEachIndexed { chunk, indexes ->
                    PlaybackTrace.event(ctx, "shuffle_order", "generation" to build,
                        "source" to PlaybackTrace.token(ctx.currentQueueId), "chunk" to chunk,
                        "entries" to indexes.joinToString(",") { "$it:${PlaybackTrace.audio(q[it])}:${PlaybackTrace.recording(q[it])}" })
                }
            }
        }

        /** Reconcile the active queue without restarting the current item. */
        fun syncSources(audios: List<Audio>): Boolean {
            val desired = audios.distinctBy(PersistentShuffle::keyOf)
            val wanted = desired.map(PersistentShuffle::keyOf).toSet()
            var changed = false
            val currentIndex = exoplayer.currentMediaItemIndex
            val keep = HashMap<String, Int>()
            for (i in currentQueue.indices) {
                val key = PersistentShuffle.keyOf(currentQueue[i])
                if (key !in keep || i == currentIndex) keep[key] = i
            }
            for (i in currentQueue.indices.reversed()) {
                val key = PersistentShuffle.keyOf(currentQueue[i])
                if (key !in wanted || keep[key] != i) {
                    exoplayer.removeMediaItem(i)
                    changed = true
                }
            }
            // Re-evaluate after removals, so duplicate current entries cannot survive.
            currentQueue = currentAudiosInMediaOrder()
            val have = currentQueue.map(PersistentShuffle::keyOf).toHashSet()
            val additions = desired.filter { have.add(PersistentShuffle.keyOf(it)) }
            if (additions.isNotEmpty()) {
                currentQueue = currentQueue + additions
                exoplayer.addMediaSources(additions.map(::makeMediaSource))
                changed = true
            }
            if (changed && exoplayer.shuffleModeEnabled) applyPersistentShuffleOrder()
            if (changed) {
                cancelPreload("queue_sync")
                trace("queue_sync", "desired" to desired.size, "size" to currentQueue.size)
            }
            return changed
        }

        fun insertSourceAfterCurrent(audio: Audio) {
            cancelPreload("insert_after_current")
            val at = exoplayer.currentMediaItemIndex + 1
            currentQueue = ArrayList(currentAudiosInMediaOrder()).apply { add(at, audio) }
            trace("insert", "at" to at, "track" to PlaybackTrace.audio(audio))
            exoplayer.addMediaSource(at, makeMediaSource(audio))
        }

        // FENRIR-CI: дозапись новых треков в КОНЕЦ текущей очереди с дедупликацией
        // (по стабильному ключу PersistentShuffle, независимо от смены VK URL). Обновляет currentQueue,
        // добавляет медиаисточники в exoplayer и, если включён шафл, пересобирает
        // персистентный шафл-порядок по всей расширенной очереди. Возвращает true,
        // если что-то реально добавлено.
        fun appendSources(newAudios: List<Audio>): Boolean {
            if (newAudios.isEmpty() || currentQueue.isEmpty()) {
                return false
            }
            val existing = HashSet<String>(currentQueue.size)
            for (a in currentQueue) {
                existing.add(PersistentShuffle.keyOf(a))
            }
            val toAdd = ArrayList<Audio>()
            val newSources = ArrayList<MediaSource>()
            for (a in newAudios) {
                val key = PersistentShuffle.keyOf(a)
                if (existing.add(key)) {
                    toAdd.add(a)
                    newSources.add(makeMediaSource(a))
                }
            }
            if (toAdd.isEmpty()) {
                return false
            }
            cancelPreload("append_sources")
            trace("append", "requested" to newAudios.size, "added" to toAdd.size)
            currentQueue = ArrayList(currentQueue).apply { addAll(toAdd) }
            exoplayer.addMediaSources(newSources)
            if (exoplayer.shuffleModeEnabled) {
                applyPersistentShuffleOrder()
            }
            return true
        }

        fun play() {
            if (isPrepared) {
                if (exoplayer.playerError != null) {
                    cancelPreloadAndCrossfade("play_after_error")
                    deferredTracks.clear()
                    errorsCount = 0
                    errorTrackKey = null
                    exoplayer.prepare()
                }
                if (exoplayer.playbackState == Player.STATE_ENDED && exoplayer.shuffleModeEnabled) {
                    cancelPreloadAndCrossfade("play_after_ended")
                    // Re-anchor after a completed or manually-skipped partial pass;
                    // play the next eligible item, not the just-ended item again.
                    applyPersistentShuffleOrder()
                    if (exoplayer.hasNextMediaItem()) exoplayer.seekToNextMediaItem()
                }
                exoplayer.play()
            }
        }

        fun prev() {
            cancelPreloadAndCrossfade("command_previous")
            trace("command_previous")
            exoplayer.seekToPrevious()
        }

        fun next() {
            cancelPreloadAndCrossfade("command_next")
            trace("command_next")
            exoplayer.seekToNext()
        }

        fun playAt(position: Int, explicitSelection: Boolean = false, startPositionMs: Long = 0L) {
            cancelPreloadAndCrossfade("command_play_at")
            crossfadeSuppressedForCurrentTrack = false
            val targetPos = startPositionMs.coerceAtLeast(0L)
            trace("command_play_at", "target" to position, "explicit" to explicitSelection, "posMs" to targetPos)
            exoplayer.seekTo(position, targetPos)
            // FENRIR-CI: ручной выбор трека в очереди при персистентном шафле. История прохода
            // лежит в начале перестановки (до текущего трека), поэтому выбор трека оттуда
            // раньше уводил плеер дальше по истории — подряд звучали уже прослушанные треки.
            // Перестраиваем порядок от выбранного трека: прослушанные — до него, ещё не
            // звучавшие — после. Кнопки «Вперёд/Назад» порядок не перестраивают.
            if (explicitSelection && MyMusicPolicy.reanchorOnExplicitSelection(
                    exoplayer.shuffleModeEnabled, mService.get()?.currentQueueId
                )
            ) {
                trace("shuffle_reanchor", "target" to position)
                applyPersistentShuffleOrder()
            }
            exoplayer.play()
        }

        fun stop() {
            cancelPreloadAndCrossfade("stop")
            isPreparing = false
            isPrepared = false
            isPlaying = false
            exoplayer.stop()
        }

        fun release() {
            trace("release")
            traceHandler.removeCallbacks(heartbeat)
            cancelPreloadAndCrossfade("release")
            stop()
            deckA.clearMediaItems()
            deckA.release()
            deckB.clearMediaItems()
            deckB.release()
            mService.get()?.broadcastAudioSessionClose()
            cancelableJob.cancel()
        }

        fun pause() {
            cancelPreloadAndCrossfade("pause")
            if (isPlaying) {
                exoplayer.pause()
            }
        }

        val duration: Long
            get() = if (exoplayer.duration == C.TIME_UNSET) -1 else exoplayer.duration

        val position: Long
            get() = if (exoplayer.currentPosition == C.TIME_UNSET) -1 else exoplayer.currentPosition

        fun seek(whereto: Long): Long {
            cancelPreloadAndCrossfade("seek")
            trace("command_seek", "targetMs" to whereto)
            exoplayer.seekTo(whereto)
            return whereto
        }

        val bufferPercent: Int
            get() = exoplayer.bufferedPercentage

        val bufferPos: Long
            get() = exoplayer.bufferedPosition

        val itemIndex: Int
            get() = exoplayer.currentMediaItemIndex

        val queueIndex: Int
            get() {
                if (exoplayer.shuffleModeEnabled) {
                    val s = getShuffleOrderIndexes()
                    for ((i, element) in s.withIndex()) {
                        if (element == exoplayer.currentMediaItemIndex) {
                            return i
                        }
                    }
                    return 0
                }
                return exoplayer.currentMediaItemIndex
            }

        val currentAudio: Audio?
            get() = exoplayer.currentMediaItem?.localConfiguration?.tag as? Audio

        fun getShuffleOrderIndexes(player: ExoPlayer = exoplayer): List<Int> {
            val result = mutableListOf<Int>()
            if (player.shuffleModeEnabled) {
                val shuffleOrder = player.shuffleOrder
                var index = shuffleOrder.firstIndex

                while (index != C.INDEX_UNSET) {
                    result.add(index)
                    index = shuffleOrder.getNextIndex(index)
                }
            } else {
                for (i in 0 until player.mediaItemCount) {
                    result.add(i)
                }
            }

            return result
        }

        val currentAudios: List<Audio>
            get() {
                val ret = ArrayList<Audio>(exoplayer.mediaItemCount)
                for (i in getShuffleOrderIndexes()) {
                    val audio = exoplayer.getMediaItemAt(i).localConfiguration?.tag as? Audio
                    if (audio != null) {
                        ret.add(audio)
                    }
                }
                return ret
            }

        val currentMediaItem: MediaItem?
            get() = exoplayer.currentMediaItem

        var shuffleMode: Boolean
            get() = exoplayer.shuffleModeEnabled
            set(shuffleMode) {
                if (exoplayer.shuffleModeEnabled == shuffleMode) {
                    return
                }
                cancelPreload("shuffle_mode_changed")
                if (shuffleMode) {
                    // FENRIR-CI: включаем шафл по всей очереди с учётом уже прозвучавших треков.
                    applyPersistentShuffleOrder()
                }
                trace("shuffle_mode", "enabled" to shuffleMode)
                exoplayer.shuffleModeEnabled = shuffleMode
            }

        var repeatMode: Int
            get() = exoplayer.repeatMode
            set(repeatMode) {
                cancelPreload("repeat_mode_changed")
                exoplayer.repeatMode = repeatMode
            }

        private val tracePlayerId = java.util.UUID.randomUUID().toString()
        private var orderGeneration = 0L
        private var twoThirdsLogged = false
        private var heartbeatTicks = 0
        private val knownDurations = HashMap<String, Long>()
        private val traceHandler = Handler(Looper.getMainLooper())
        private val heartbeat = object : Runnable {
            override fun run() {
                if (!exoplayer.isPlaying) return
                if (heartbeatTicks++ % 15 == 0) trace("heartbeat")
                rememberAndMarkCurrent()
                maybePreloadNextTrack()
                maybeScheduleOrTriggerCrossfade()
                traceHandler.postDelayed(this, 1_000)
            }
        }

        private val crossfadeTriggerRunnable = Runnable {
            maybeScheduleOrTriggerCrossfade()
        }

        private val crossfadeFadeRunnable = object : Runnable {
            override fun run() {
                val outgoing = fadingOutPlayer ?: return
                val totalMs = crossfadeActiveMs.coerceAtLeast(1L)
                val elapsed = (SystemClock.elapsedRealtime() - crossfadeStartElapsedMs).coerceAtLeast(0L)
                val progress = (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                val (outGain, inGain) = CrossfadePolicy.equalPowerGains(progress)
                outgoing.volume = outGain
                exoplayer.volume = inGain
                if (progress >= 1f) {
                    finishFadeOut("completed")
                } else {
                    traceHandler.postDelayed(this, 40L)
                }
            }
        }

        private fun cancelPreload(reason: String) {
            traceHandler.removeCallbacks(crossfadeTriggerRunnable)
            if (preloadedIndex == C.INDEX_UNSET && fadingOutPlayer != null) {
                return
            }
            if (preloadedIndex != C.INDEX_UNSET) {
                preloadedIndex = C.INDEX_UNSET
                preloadedTrackKey = null
                preloadedReady = false
                if (fadingOutPlayer !== auxPlayer) {
                    auxPlayer.playWhenReady = false
                    auxPlayer.stop()
                    auxPlayer.clearMediaItems()
                    auxPlayer.volume = 1f
                }
                trace("crossfade_preload_cancel", "reason" to reason)
            }
        }

        private fun finishFadeOut(reason: String) {
            traceHandler.removeCallbacks(crossfadeFadeRunnable)
            val outgoing = fadingOutPlayer ?: return
            fadingOutPlayer = null
            outgoing.volume = 1f
            outgoing.pause()
            outgoing.stop()
            outgoing.clearMediaItems()
            exoplayer.volume = 1f
            trace("crossfade_end", "reason" to reason)
        }

        private fun cancelPreloadAndCrossfade(reason: String) {
            traceHandler.removeCallbacks(crossfadeTriggerRunnable)
            cancelPreload(reason)
            finishFadeOut(reason)
        }

        private fun maybePreloadNextTrack() {
            if (fadingOutPlayer != null || crossfadeSuppressedForCurrentTrack) {
                return
            }
            val crossfadeMs = Settings.get().main().audioCrossfadeMs
            val currentIndex = exoplayer.currentMediaItemIndex
            val nextIndex = exoplayer.nextMediaItemIndex
            val pos = exoplayer.currentPosition
            val dur = exoplayer.duration
            if (!CrossfadePolicy.shouldPreloadNext(
                    exoplayer.isPlaying,
                    crossfadeMs,
                    exoplayer.repeatMode,
                    pos,
                    dur,
                    currentIndex,
                    nextIndex
                )
            ) {
                return
            }
            val nextAudio = currentQueue.getOrNull(nextIndex) ?: return
            if (nextIndex >= exoplayer.mediaItemCount) return
            val nextItem = exoplayer.getMediaItemAt(nextIndex)
            if (nextItem.localConfiguration?.uri?.toString()?.contains("audio_error.ogg") == true) {
                return
            }
            val nextKey = PersistentShuffle.keyOf(nextAudio)
            if (preloadedIndex == nextIndex && preloadedTrackKey == nextKey) {
                return
            }
            cancelPreload("retarget")
            preloadedIndex = nextIndex
            preloadedTrackKey = nextKey
            preloadedReady = false
            auxPlayer.volume = 0f
            auxPlayer.playWhenReady = false
            auxPlayer.setMediaSource(buildMediaSource(nextItem, nextAudio))
            auxPlayer.prepare()
            trace(
                "crossfade_preload",
                "nextIndex" to nextIndex,
                "nextTrack" to PlaybackTrace.audio(nextAudio),
                "remainingMs" to (dur - pos)
            )
        }

        private fun maybeScheduleOrTriggerCrossfade() {
            traceHandler.removeCallbacks(crossfadeTriggerRunnable)
            if (fadingOutPlayer != null || crossfadeSuppressedForCurrentTrack) {
                return
            }
            val crossfadeMs = Settings.get().main().audioCrossfadeMs
            val currentIndex = exoplayer.currentMediaItemIndex
            val nextIndex = exoplayer.nextMediaItemIndex
            val pos = exoplayer.currentPosition
            val dur = exoplayer.duration
            if (crossfadeMs <= 0L || !exoplayer.isPlaying ||
                exoplayer.repeatMode == Player.REPEAT_MODE_ONE ||
                nextIndex == C.INDEX_UNSET ||
                nextIndex != preloadedIndex ||
                !preloadedReady ||
                auxPlayer.playbackState != Player.STATE_READY
            ) {
                return
            }
            if (!CrossfadePolicy.isTrackEligible(crossfadeMs, dur) || pos < 0L) {
                return
            }
            val remainingMs = dur - pos
            if (CrossfadePolicy.shouldTriggerCrossfade(
                    exoplayer.isPlaying,
                    crossfadeMs,
                    exoplayer.repeatMode,
                    pos,
                    dur,
                    currentIndex,
                    nextIndex,
                    preloadedReady
                )
            ) {
                startCrossfade(crossfadeMs)
            } else if (remainingMs > crossfadeMs && remainingMs <= crossfadeMs + 1_500L) {
                traceHandler.postDelayed(
                    crossfadeTriggerRunnable,
                    (remainingMs - crossfadeMs).coerceAtLeast(16L)
                )
            }
        }

        private fun startCrossfade(crossfadeMs: Long) {
            if (fadingOutPlayer != null || !preloadedReady || auxPlayer.playbackState != Player.STATE_READY) {
                return
            }
            val outgoing = exoplayer
            val incoming = auxPlayer
            val nextIdx = preloadedIndex
            val count = outgoing.mediaItemCount
            if (nextIdx !in 0 until count || incoming.mediaItemCount != 1) {
                cancelPreload("invalid_state")
                return
            }
            val items = ArrayList<MediaItem>(count)
            for (i in 0 until count) {
                items.add(outgoing.getMediaItemAt(i))
            }
            val oldItem = outgoing.currentMediaItem
            val oldAudio = oldItem?.localConfiguration?.tag as? Audio
            val oldPos = outgoing.currentPosition
            val oldDur = outgoing.duration
            val oldIndex = outgoing.currentMediaItemIndex
            markProgress(oldAudio, oldPos, oldDur, oldItem?.localConfiguration?.uri?.toString())

            if (nextIdx > 0) {
                incoming.addMediaItems(0, items.subList(0, nextIdx))
            }
            if (nextIdx + 1 < count) {
                incoming.addMediaItems(items.subList(nextIdx + 1, count))
            }
            val wasShuffle = outgoing.shuffleModeEnabled
            val wasRepeat = outgoing.repeatMode
            incoming.repeatMode = wasRepeat
            if (wasShuffle) {
                val order = getShuffleOrderIndexes(outgoing).toIntArray()
                if (order.size == count) {
                    incoming.setShuffleOrder(MusicShuffleOrder(order, System.nanoTime()))
                }
            }
            incoming.shuffleModeEnabled = wasShuffle

            outgoing.setAudioAttributes(musicAudioAttributes, false)
            outgoing.setHandleAudioBecomingNoisy(false)
            incoming.setAudioAttributes(musicAudioAttributes, true)
            incoming.setHandleAudioBecomingNoisy(true)

            preloadedIndex = C.INDEX_UNSET
            preloadedTrackKey = null
            preloadedReady = false
            fadingOutPlayer = outgoing
            exoplayer = incoming
            auxPlayer = outgoing
            isPreparing = false
            isPrepared = true
            isPlaying = true
            errorsCount = 0
            errorTrackKey = null
            twoThirdsLogged = false
            crossfadeSuppressedForCurrentTrack = false
            crossfadeStartElapsedMs = SystemClock.elapsedRealtime()
            crossfadeActiveMs = crossfadeMs.coerceAtMost(
                (oldDur - oldPos).coerceAtLeast(CrossfadePolicy.MIN_TRIGGER_REMAINING_MS)
            )

            val newAudioSessionId = incoming.audioSessionId
            if (newAudioSessionId != C.AUDIO_SESSION_ID_UNSET && newAudioSessionId != lastAudioSessionId) {
                lastAudioSessionId = newAudioSessionId
                mService.get()?.broadcastAudioSession()
            }

            incoming.volume = 0f
            mService.get()?.switchMediaSessionPlayer(incoming)
            incoming.play()

            val nextItem = items[nextIdx]
            trace(
                "crossfade_start",
                "oldIndex" to oldIndex,
                "oldTrack" to PlaybackTrace.audio(oldAudio),
                "oldMs" to oldPos,
                "oldDurMs" to oldDur,
                "crossfadeMs" to crossfadeActiveMs
            )
            handleMediaItemActivated(nextItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            mService.get()?.notifyChange(QUEUE_CHANGED)
            traceHandler.removeCallbacks(crossfadeFadeRunnable)
            traceHandler.post(crossfadeFadeRunnable)
        }

        private fun handleMediaItemActivated(
            mediaItem: MediaItem?,
            @MediaItemTransitionReason reason: Int
        ) {
            trace("transition", "reason" to reason)
            twoThirdsLogged = false
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && exoplayer.shuffleModeEnabled) {
                val ctx = mService.get()
                if (ctx != null && PersistentShuffle.isPassComplete(ctx, ctx.currentQueueId, currentQueue)) {
                    trace("pass_boundary")
                    applyPersistentShuffleOrder()
                }
            }
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                || reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
            ) {
                mService.get()?.onceCloseMiniPlayer = false
                mService.get()?.notifyChange(META_CHANGED)
                mService.get()?.saveResumeState()

                // Manual previous/next and external controller seeks can enter history.
                // Re-anchor so the automatic successor is never another history item.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && exoplayer.shuffleModeEnabled) {
                    applyPersistentShuffleOrder()
                }

                val accountId = Settings.get().accounts().current
                val audio = mediaItem?.localConfiguration?.tag as? Audio
                if (audio != null && !Utils.isHiddenAccount(accountId) && !audio.isLocalServer && !audio.isLocal) {
                    if (mediaItem.localConfiguration?.uri?.toString()
                            ?.contains("audio_error.ogg") == true
                    ) {
                        mService.get()?.notifyTrackUnavailable(audio)
                    }
                    // FENRIR-CI: в «Папку с загруженной музыкой» кэшируем только треки
                    // очереди «Моей музыки» — не из поиска, чужих плейлистов и т. п.
                    val inMyMusic = MyMusicPolicy.shouldTransparentCache(
                        mService.get()?.currentQueueId, accountId
                    )
                    if (Settings.get().main().isForce_cache && !inMyMusic) {
                        trace("transparent_cache_skipped", "reason" to "not_my_music")
                    }
                    if (Settings.get().main().isForce_cache && inMyMusic
                        && (!audio.isHLS || FenrirNative.isNativeLoaded || Settings.get()
                            .main().isUse_api_5_90_for_audio)
                        && audio.url?.contains("audio_api_unavailable") != true
                    ) {
                        val localPath = GetLocalTrackLink(audio)?.toUri()?.path
                        val localFile = if (!localPath.isNullOrEmpty()) File(localPath) else null
                        if (localFile == null || !localFile.isFile ||
                            localFile.length() < MIN_VALID_AUDIO_BYTES
                        ) {
                            try {
                                WorkManager.getInstance(Includes.provideApplicationContext())
                                    .enqueueUniqueWork(
                                        "transparent_cache_${audio.ownerId}_${audio.id}",
                                        ExistingWorkPolicy.KEEP,
                                        TransparentCacheWorker.makeRequest(audio, accountId)
                                    )
                            } catch (_: Exception) {
                            }
                        }
                    }
                    var single = audioInteractor.trackEvents(
                        accountId,
                        audio
                    )
                    if (Settings.get()
                            .main()
                            .isAudioBroadcastActive
                    ) {
                        single = single.andThen(
                            audioInteractor.sendBroadcast(
                                accountId,
                                audio.ownerId,
                                audio.id,
                                audio.accessKey,
                                setOf(accountId)
                            )
                        )
                    }
                    cancelableJob.set(
                        single.hiddenIO()
                    )
                }
            }
        }

        private fun markProgress(audio: Audio?, position: Long, duration: Long, uri: String?) {
            val ctx = mService.get() ?: return
            if (!exoplayer.shuffleModeEnabled || audio == null || uri?.contains("audio_error.ogg") == true) return
            val actual = duration.takeIf { it > 0 }
                ?: knownDurations[PersistentShuffle.keyOf(audio)]
                ?: audio.duration.toLong().times(1000).takeIf { it > 0 }
                ?: return
            if (dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(position, actual)
                && !PersistentShuffle.wasPlayed(ctx, ctx.currentQueueId, audio)) {
                PersistentShuffle.markPlayed(ctx, ctx.currentQueueId, audio)
            }
        }

        private fun rememberAndMarkCurrent() {
            val item = exoplayer.currentMediaItem ?: return
            val audio = item.localConfiguration?.tag as? Audio ?: return
            val duration = exoplayer.duration
            if (duration > 0) knownDurations[PersistentShuffle.keyOf(audio)] = duration
            if (!twoThirdsLogged && dev.ragnarok.fenrir.util.PlaybackProgress.reachedTwoThirds(exoplayer.currentPosition, duration)) {
                twoThirdsLogged = true
                trace("two_thirds")
            }
            markProgress(audio, exoplayer.currentPosition, duration, item.localConfiguration?.uri?.toString())
        }

        private fun currentAudiosInMediaOrder(): List<Audio> =
            (0 until exoplayer.mediaItemCount).mapNotNull {
                exoplayer.getMediaItemAt(it).localConfiguration?.tag as? Audio
            }

        private fun trace(event: String, vararg fields: Pair<String, Any?>) {
            val ctx = mService.get() ?: return
            PlaybackTrace.event(ctx, event,
                "player" to tracePlayerId,
                "source" to PlaybackTrace.token(ctx.currentQueueId),
                "recording" to PlaybackTrace.recording(currentAudio),
                "track" to PlaybackTrace.audio(currentAudio), "index" to exoplayer.currentMediaItemIndex,
                "size" to exoplayer.mediaItemCount, "orderGeneration" to orderGeneration,
                "positionMs" to exoplayer.currentPosition, "durationMs" to exoplayer.duration,
                "expectedMs" to (currentAudio?.duration?.toLong()?.times(1000)),
                "bufferedMs" to exoplayer.bufferedPosition, "state" to exoplayer.playbackState,
                "shuffle" to exoplayer.shuffleModeEnabled, "repeat" to exoplayer.repeatMode,
                "errors" to errorsCount, *fields)
        }

        private fun attachPlayerListeners(target: ExoPlayer) {
            target.repeatMode = Player.REPEAT_MODE_OFF
            target.shuffleOrder = MusicShuffleOrder(0)

            target.addAnalyticsListener(object : AnalyticsListener {
                override fun onLoadError(
                    eventTime: AnalyticsListener.EventTime,
                    loadEventInfo: LoadEventInfo,
                    mediaLoadData: MediaLoadData,
                    error: IOException,
                    wasCanceled: Boolean
                ) {
                    if (target === auxPlayer && fadingOutPlayer == null && preloadedIndex != C.INDEX_UNSET) {
                        trace(
                            "crossfade_preload_load_error",
                            "error" to error.javaClass.simpleName,
                            "httpCode" to (error as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode,
                            "canceled" to wasCanceled
                        )
                        return
                    }
                    if (target !== exoplayer) return
                    // Analytics callback is on player application looper. No URI/query strings.
                    trace("load_error", "error" to error.javaClass.simpleName,
                        "httpCode" to (error as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode,
                        "bytes" to loadEventInfo.bytesLoaded, "loadMs" to loadEventInfo.loadDurationMs,
                        "dataType" to mediaLoadData.dataType, "scheme" to loadEventInfo.uri.scheme,
                        "canceled" to wasCanceled, "window" to eventTime.windowIndex)
                }
            })
            target.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(@Player.State state: Int) {
                    if (target === fadingOutPlayer) {
                        if (state == Player.STATE_ENDED) {
                            finishFadeOut("outgoing_ended")
                        }
                        return
                    }
                    if (target === auxPlayer) {
                        if (state == Player.STATE_READY && preloadedIndex != C.INDEX_UNSET) {
                            preloadedReady = true
                            maybeScheduleOrTriggerCrossfade()
                        }
                        return
                    }
                    if (target !== exoplayer) return
                    trace("playback_state", "state" to state)
                    when (state) {
                        Player.STATE_READY -> if (isPreparing) {
                            isPreparing = false
                            isPrepared = true
                            mService.get()?.notifyChange(PREPARED)
                            exoplayer.play()
                        }

                        Player.STATE_ENDED -> {
                            rememberAndMarkCurrent()
                            pause()
                        }

                        else -> {
                        }
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    if (target !== exoplayer) return
                    trace("is_playing", "playing" to isPlaying)
                    traceHandler.removeCallbacks(heartbeat)
                    if (isPlaying) {
                        rememberAndMarkCurrent()
                        maybePreloadNextTrack()
                        maybeScheduleOrTriggerCrossfade()
                        traceHandler.postDelayed(heartbeat, 1_000)
                    } else {
                        traceHandler.removeCallbacks(crossfadeTriggerRunnable)
                    }
                    if (!isPlaying) {
                        rememberAndMarkCurrent()
                        mService.get()?.saveResumeState()
                        mService.get()?.scheduleDelayedShutdown()
                    } else {
                        mService.get()?.onPlaybackStarted()
                    }
                }

                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    @Player.PlayWhenReadyChangeReason reason: Int
                ) {
                    if (target !== exoplayer) return
                    trace("play_when_ready", "ready" to playWhenReady, "reason" to reason)
                    if (!playWhenReady) {
                        cancelPreloadAndCrossfade("play_when_ready_false")
                    }
                    if (isPlaying != playWhenReady) {
                        isPlaying = playWhenReady
                        mService.get()?.notifyChange(PLAY_STATE_CHANGED)
                    }
                }

                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    @MediaItemTransitionReason reason: Int
                ) {
                    super.onMediaItemTransition(mediaItem, reason)
                    if (target !== exoplayer) return
                    crossfadeSuppressedForCurrentTrack = false
                    cancelPreload("transition")
                    handleMediaItemActivated(mediaItem, reason)
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    super.onEvents(player, events)
                    if (target !== exoplayer) return
                    if ((events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) || events.contains(
                            Player.EVENT_REPEAT_MODE_CHANGED
                        )) && !events.contains(Player.EVENT_TIMELINE_CHANGED)
                    ) {
                        mService.get()?.refreshMediaButtonCustomLayout()
                    } else if (events.contains(Player.EVENT_TRACKS_CHANGED)
                        && !events.contains(Player.EVENT_TIMELINE_CHANGED)
                    ) {
                        mService.get()?.notifyChange(TRACK_CHANGED)
                    }
                }

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    super.onAudioSessionIdChanged(audioSessionId)
                    if (target !== exoplayer) return
                    lastAudioSessionId = audioSessionId
                    mService.get()?.broadcastAudioSession()
                }

                // FENRIR-CI: любая смена состава очереди -> сохраняем её для возобновления;
                // для восстановленной очереди здесь же включаем сохранённый шафл.
                override fun onTimelineChanged(
                    timeline: Timeline,
                    @Player.TimelineChangeReason reason: Int
                ) {
                    if (target !== exoplayer) return
                    trace("timeline", "reason" to reason, "windows" to timeline.windowCount)
                    if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                        return
                    }
                    val service = mService.get() ?: return
                    if (pendingRestoreShuffle && exoplayer.mediaItemCount > 0) {
                        pendingRestoreShuffle = false
                        if (exoplayer.mediaItemCount == currentQueue.size) {
                            shuffleMode = true
                            service.notifyChange(SHUFFLE_MODE_CHANGED)
                        }
                        service.notifyChange(QUEUE_CHANGED)
                        service.refreshMediaButtonCustomLayout()
                    }
                    if (exoplayer.mediaItemCount > 0 && !isPlaying) {
                        service.scheduleDelayedShutdown()
                    }
                    service.saveResumeQueue()
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (target !== exoplayer) return
                    val oldAudio = oldPosition.mediaItem?.localConfiguration?.tag as? Audio
                    markProgress(oldAudio, oldPosition.positionMs, -1,
                        oldPosition.mediaItem?.localConfiguration?.uri?.toString())
                    rememberAndMarkCurrent()
                    trace("discontinuity", "reason" to reason,
                        "oldIndex" to oldPosition.mediaItemIndex,
                        "oldTrack" to PlaybackTrace.audio(oldAudio), "oldMs" to oldPosition.positionMs,
                        "oldExpectedMs" to (oldAudio?.duration?.toLong()?.times(1000)),
                        "newIndex" to newPosition.mediaItemIndex, "newMs" to newPosition.positionMs)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (target === fadingOutPlayer) {
                        finishFadeOut("outgoing_error")
                        return
                    }
                    if (target === auxPlayer) {
                        trace(
                            "crossfade_preload_error",
                            "code" to error.errorCode,
                            "name" to error.errorCodeName
                        )
                        crossfadeSuppressedForCurrentTrack = true
                        cancelPreload("preload_error")
                        return
                    }
                    if (target !== exoplayer) return
                    cancelPreloadAndCrossfade("player_error")
                    trace("player_error", "code" to error.errorCode, "name" to error.errorCodeName,
                        "causes" to generateSequence<Throwable>(error) { it.cause }.take(8)
                            .joinToString(",") { it.javaClass.simpleName })
                    val failed = currentAudio
                    val failedKey = failed?.let(PersistentShuffle::keyOf)
                    if (failedKey != errorTrackKey) {
                        errorTrackKey = failedKey
                        errorsCount = 0
                    }
                    errorsCount++
                    if (errorsCount <= 4 && tryRebuildRestoredItem()) {
                        trace("error_rebuild_restored")
                        return
                    }
                    mService.get()?.let { service ->
                        if (errorsCount > 4) {
                            if (failedKey != null) deferredTracks.add(failedKey)
                            // Defer without marking it heard. Visit every other eligible
                            // track first; never loop endlessly over only broken entries.
                            fun eligible(index: Int): Boolean {
                                val audio = currentQueue.getOrNull(index) ?: return false
                                val key = PersistentShuffle.keyOf(audio)
                                return key != failedKey && key !in deferredTracks &&
                                    !PersistentShuffle.wasPlayed(service, service.currentQueueId, audio)
                            }
                            if (exoplayer.shuffleModeEnabled) applyPersistentShuffleOrder()
                            val order = getShuffleOrderIndexes()
                            val pos = order.indexOf(exoplayer.currentMediaItemIndex)
                            val candidates = if (pos >= 0) order.drop(pos + 1) + order.take(pos) else order
                            val next = candidates.firstOrNull(::eligible) ?: C.INDEX_UNSET
                            if (next != C.INDEX_UNSET && next != exoplayer.currentMediaItemIndex) {
                                trace("error_deferred", "target" to next)
                                errorsCount = 0
                                errorTrackKey = null
                                exoplayer.stop()
                                exoplayer.prepare()
                                exoplayer.seekTo(next, 0)
                                exoplayer.play()
                            } else {
                                trace("error_waiting_for_retry")
                                exoplayer.pause()
                            }
                        } else {
                            val index = exoplayer.currentMediaItemIndex
                            val position = exoplayer.currentPosition
                            val item = exoplayer.currentMediaItem
                            val audio = item?.localConfiguration?.tag as? Audio
                            val uri = item?.localConfiguration?.uri?.toString().orEmpty()
                            trace("error_retry", "attempt" to errorsCount, "targetMs" to position)
                            if (audio != null && !audio.isLocal && !audio.isLocalServer) {
                                // A corrupt downloaded copy must not shadow a viable VK stream.
                                if (uri.startsWith("file:") || uri.startsWith("content:")) {
                                    rejectedLocalCopies.add(PersistentShuffle.keyOf(audio))
                                }
                                RestoredUrlRefresher.invalidate(audio)
                                val rebuilt = makeMediaItem(audio)
                                if (rebuilt.localConfiguration?.uri != item.localConfiguration?.uri) {
                                    exoplayer.replaceMediaItem(index, rebuilt)
                                    if (exoplayer.shuffleModeEnabled) {
                                        applyPersistentShuffleOrder()
                                    }
                                }
                            }
                            exoplayer.stop()
                            exoplayer.prepare()
                            exoplayer.seekTo(index, position)
                            exoplayer.play()
                        }
                    }
                }
            })
        }

        init {
            trace("player_created")
            attachPlayerListeners(deckA)
            attachPlayerListeners(deckB)
        }
    }

    internal fun broadcastAudioSession() {
        if (musicPlayer.lastAudioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            Log.i(TAG, "broadcast audio session open: $musicPlayer.lastAudioSessionId")
            sendBroadcast(Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, musicPlayer.lastAudioSessionId)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            })
        } else {
            Log.e(TAG, "session id is 0? why????? THIS MIGHT BREAK EQUALIZER")
        }
    }

    internal fun broadcastAudioSessionClose() {
        if (musicPlayer.lastAudioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            Log.i(TAG, "broadcast audio session close: $musicPlayer.lastAudioSessionId")
            sendBroadcast(Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, musicPlayer.lastAudioSessionId)
            })
            musicPlayer.lastAudioSessionId = C.AUDIO_SESSION_ID_UNSET
        }
    }

    internal fun openFile(audio: Audio) {
        synchronized(this) {
            currentQueueId = null // FENRIR-CI: одиночный файл — это не «Моя музыка»
            musicPlayer.setSources(listOf(audio))
            notifyChange(QUEUE_CHANGED)
            musicPlayer.play()
        }
    }

    internal fun open(list: List<Audio>, position: Int) {
        synchronized(this) {
            currentQueueId = null // FENRIR-CI: произвольный список — не помечаем как «Моя музыка»
            musicPlayer.setSources(list, position)
            notifyChange(QUEUE_CHANGED)
            musicPlayer.playAt(position)
        }
    }

    // FENRIR-CI: живая дозапись офлайн-«довесков» в уже играющую очередь «Моей музыки».
    // Срабатывает, только если плеер готов/готовится И активная очередь помечена тем же
    // queueId — иначе no-op, чтобы не влезть в чужой запущенный плейлист.
    internal fun syncCurrentQueue(audios: List<Audio>, queueId: String) {
        synchronized(this) {
            if (currentQueueId != queueId || (!musicPlayer.isPrepared && !musicPlayer.isPreparing)) return
            if (musicPlayer.syncSources(audios)) notifyChange(QUEUE_CHANGED)
        }
    }

    internal fun appendToCurrentQueue(audios: List<Audio>, queueId: String) {
        synchronized(this) {
            if (!musicPlayer.isPrepared && !musicPlayer.isPreparing) {
                return
            }
            if (currentQueueId != queueId) {
                return
            }
            val added = musicPlayer.appendSources(audios)
            if (added) {
                notifyChange(QUEUE_CHANGED)
            }
        }
    }

    internal val bufferPercent: Int
        get() {
            synchronized(this) { return musicPlayer.bufferPercent.orZero() }
        }

    internal val bufferPos: Long
        get() {
            synchronized(this) { return musicPlayer.bufferPos.orZero() }
        }

    internal val path: String?
        get() {
            synchronized(this) { return musicPlayer.currentAudio?.url }
        }

    internal val albumName: String?
        get() {
            synchronized(this) { return musicPlayer.currentAudio?.album_title }
        }

    internal val albumCover: String?
        get() {
            synchronized(this) {
                return musicPlayer.currentAudio?.let {
                    Utils.firstNonEmptyString(
                        it.thumb_image_big,
                        it.thumb_image_very_big,
                        it.thumb_image_little
                    )
                }
            }
        }

    internal val trackName: String?
        get() {
            synchronized(this) { return musicPlayer.currentAudio?.title }
        }

    internal val artistName: String?
        get() {
            synchronized(this) { return musicPlayer.currentAudio?.artist }
        }

    internal val currentTrack: Audio?
        get() {
            synchronized(this) { return musicPlayer.currentAudio }
        }

    internal val currentTrackPos: Int
        get() {
            synchronized(this) {
                return musicPlayer.queueIndex
            }
        }

    internal fun seek(position: Long): Long {
        if (musicPlayer.isPrepared) {
            var positionTemp = position
            if (positionTemp < 0) {
                positionTemp = 0
            } else if (positionTemp > musicPlayer.duration) {
                positionTemp = musicPlayer.duration
            }
            val result = musicPlayer.seek(positionTemp)
            return result
        }
        return -1
    }

    internal fun position(): Long {
        return if (musicPlayer.isPrepared) musicPlayer.position else -1
    }

    internal fun duration(): Long {
        return if (musicPlayer.isPrepared) musicPlayer.duration else -1
    }

    internal val queue: List<Audio>
        get() = synchronized(this) { musicPlayer.currentAudios }

    internal fun canPlayAfterCurrent(): Boolean {
        synchronized(this) {
            return musicPlayer.itemIndex >= 0 && !musicPlayer.shuffleMode
        }
    }

    internal fun playAfterCurrent(audio: Audio) {
        synchronized(this) {
            val current = musicPlayer.itemIndex
            if (current <= 0) {
                return
            }
            musicPlayer.insertSourceAfterCurrent(audio)
            notifyChange(QUEUE_CHANGED)
        }
    }

    internal fun play() {
        synchronized(this) {
            if (musicPlayer.isPrepared) {
                musicPlayer.play()
            }
        }
    }

    internal fun pause() {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Pausing playback")
        synchronized(this) {
            if (musicPlayer.isPlaying) {
                musicPlayer.pause()
            }
        }
    }

    internal fun prev() {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Going to previous track")
        synchronized(this) {
            musicPlayer.prev()
        }
    }

    internal fun next() {
        if (Constants.IS_DEBUG) Logger.d(TAG, "Going to previous track")
        synchronized(this) {
            musicPlayer.next()
        }
    }

    internal fun skip(pos: Int, force: Boolean) {
        if (!force && pos == currentTrackPos)
            return
        var tmpPos = pos
        if (musicPlayer.shuffleMode) {
            val s = musicPlayer.getShuffleOrderIndexes()
            if (s.size <= tmpPos) {
                return
            }
            tmpPos = s[tmpPos]
        }
        if (Constants.IS_DEBUG) Logger.d(TAG, "Going to next track")
        synchronized(this) {
            musicPlayer.playAt(tmpPos, explicitSelection = true)
            if (musicPlayer.shuffleMode) {
                // Порядок мог перестроиться — экран очереди должен перечитать его.
                notifyChange(QUEUE_CHANGED)
            }
        }
    }

    internal fun refresh() {
        notifyChange(REFRESH)
    }

    class MusicShuffleOrder private constructor(
        private val shuffled: IntArray,
        private val random: Random
    ) : ShuffleOrder {
        private val indexInShuffled: IntArray = IntArray(shuffled.size)

        constructor(length: Int) : this(length, Random(System.nanoTime()))
        constructor(length: Int, randomSeed: Long) : this(length, Random(randomSeed))
        constructor(shuffledIndices: IntArray, randomSeed: Long) : this(
            shuffledIndices.copyOf(
                shuffledIndices.size
            ), Random(randomSeed)
        )

        private constructor(length: Int, random: Random) : this(
            createShuffledList(length, random),
            random
        )

        init {
            for (i in shuffled.indices) {
                indexInShuffled[shuffled[i]] = i
            }
        }

        override fun getLength(): Int {
            return shuffled.size
        }

        override fun getNextIndex(index: Int): Int {
            var shuffledIndex = indexInShuffled[index]
            return if (++shuffledIndex < shuffled.size) shuffled[shuffledIndex] else C.INDEX_UNSET
        }

        override fun getPreviousIndex(index: Int): Int {
            var shuffledIndex = indexInShuffled[index]
            return if (--shuffledIndex >= 0) shuffled[shuffledIndex] else C.INDEX_UNSET
        }

        override fun getLastIndex(): Int {
            return if (shuffled.isNotEmpty()) shuffled[shuffled.size - 1] else C.INDEX_UNSET
        }

        override fun getFirstIndex(): Int {
            return if (shuffled.isNotEmpty()) shuffled[0] else C.INDEX_UNSET
        }

        override fun cloneAndInsert(insertionIndex: Int, insertionCount: Int): ShuffleOrder {
            val insertionPoints = IntArray(insertionCount)
            val insertionValues = IntArray(insertionCount)
            for (i in 0..<insertionCount) {
                insertionPoints[i] = random.nextInt(shuffled.size + 1)
                val swapIndex = random.nextInt(i + 1)
                insertionValues[i] = insertionValues[swapIndex]
                insertionValues[swapIndex] = i + insertionIndex
            }
            insertionPoints.sort()
            val newShuffled = IntArray(shuffled.size + insertionCount)
            var indexInOldShuffled = 0
            var indexInInsertionList = 0
            for (i in 0..<shuffled.size + insertionCount) {
                if (indexInInsertionList < insertionCount
                    && indexInOldShuffled == insertionPoints[indexInInsertionList]
                ) {
                    newShuffled[i] = insertionValues[indexInInsertionList++]
                } else {
                    newShuffled[i] = shuffled[indexInOldShuffled++]
                    if (newShuffled[i] >= insertionIndex) {
                        newShuffled[i] += insertionCount
                    }
                }
            }
            return MusicShuffleOrder(newShuffled, Random(random.nextLong()))
        }

        override fun cloneAndRemove(indexFrom: Int, indexToExclusive: Int): ShuffleOrder {
            val numberOfElementsToRemove = indexToExclusive - indexFrom
            val newShuffled = IntArray(shuffled.size - numberOfElementsToRemove)
            var foundElementsCount = 0
            for (i in shuffled.indices) {
                if (shuffled[i] in indexFrom..<indexToExclusive) {
                    foundElementsCount++
                } else {
                    newShuffled[i - foundElementsCount] =
                        if (shuffled[i] >= indexFrom) shuffled[i] - numberOfElementsToRemove else shuffled[i]
                }
            }
            return MusicShuffleOrder(newShuffled, Random(random.nextLong()))
        }

        override fun cloneAndMove(
            indexFrom: Int,
            indexToExclusive: Int,
            newIndexFrom: Int
        ): ShuffleOrder {
            require(indexFrom in 0..shuffled.size && indexToExclusive in indexFrom..shuffled.size)
            val count = indexToExclusive - indexFrom
            require(newIndexFrom in 0..shuffled.size - count)
            val newShuffled = shuffled.map { index ->
                if (index in indexFrom until indexToExclusive) {
                    newIndexFrom + index - indexFrom
                } else {
                    val removed = if (index >= indexToExclusive) index - count else index
                    if (removed >= newIndexFrom) removed + count else removed
                }
            }.toIntArray()
            return MusicShuffleOrder(newShuffled, Random(random.nextLong()))
        }

        override fun cloneAndClear(): ShuffleOrder {
            return MusicShuffleOrder( /* length= */0, Random(random.nextLong()))
        }

        companion object {
            internal fun createShuffledList(length: Int, random: Random): IntArray {
                val shuffled = IntArray(length)
                for (i in 0..<length) {
                    val swapIndex = random.nextInt(i + 1)
                    shuffled[i] = shuffled[swapIndex]
                    shuffled[swapIndex] = i
                }
                return shuffled
            }
        }
    }

    private class ServiceStub(service: MusicPlaybackService) : IAudioPlayerService.Stub() {
        private val mService: WeakReference<MusicPlaybackService> = WeakReference(service)
        override fun openFile(audio: Audio) {
            mService.get()?.openFile(audio)
        }

        override fun open(list: List<Audio>, position: Int) {
            mService.get()?.open(list, position)
        }

        override fun stop() {
            mService.get()?.pause()
            mService.get()?.stopPlaybackService("stub_stop")
        }

        override fun pause() {
            mService.get()?.pause()
        }

        override fun play() {
            mService.get()?.play()
        }

        override fun prev() {
            mService.get()?.prev()
        }

        override fun next() {
            mService.get()?.next()
        }

        override fun setShuffleMode(shuffleMode: Int) {
            mService.get()?.shuffleMode = shuffleMode != 0
        }

        override fun setRepeatMode(repeatMode: Int) {
            mService.get()?.repeatMode = repeatMode
        }

        override fun closeMiniPlayer() {
            mService.get()?.onceCloseMiniPlayer = true
        }

        override fun refresh() {
            mService.get()?.refresh()
        }

        override fun isPlaying(): Boolean {
            return mService.get()?.musicPlayer?.isPlaying == true
        }

        override fun isPreparing(): Boolean {
            return mService.get()?.musicPlayer?.isPreparing == true
        }

        override fun isInitialized(): Boolean {
            return mService.get()?.musicPlayer?.isPrepared == true
        }

        override fun canPlayAfterCurrent(): Boolean {
            return mService.get()?.canPlayAfterCurrent() == true
        }

        override fun playAfterCurrent(audio: Audio) {
            mService.get()?.playAfterCurrent(audio)
        }

        override fun getQueue(): List<Audio>? {
            return mService.get()?.queue
        }

        override fun duration(): Long {
            return mService.get()?.duration() ?: -1
        }

        override fun position(): Long {
            return mService.get()?.position() ?: -1
        }

        override fun getMiniplayerVisibility(): Boolean {
            return mService.get()?.onceCloseMiniPlayer != true && mService.get()?.currentTrack != null
        }

        override fun seek(position: Long): Long {
            return mService.get()?.seek(position) ?: -1
        }

        override fun skip(position: Int) {
            mService.get()?.skip(position, false)
        }

        override fun getCurrentAudio(): Audio? {
            return mService.get()?.currentTrack
        }

        override fun getCurrentAudioPos(): Int {
            return mService.get()?.currentTrackPos ?: -1
        }

        override fun getArtistName(): String? {
            return mService.get()?.artistName
        }

        override fun getTrackName(): String? {
            return mService.get()?.trackName
        }

        override fun getAlbumName(): String? {
            return mService.get()?.albumName
        }

        override fun getAlbumCover(): String? {
            return mService.get()?.albumCover
        }

        override fun getPath(): String? {
            return mService.get()?.path
        }

        override fun getShuffleMode(): Int {
            return if (mService.get()?.shuffleMode == true) SHUFFLE else SHUFFLE_NONE
        }

        override fun getRepeatMode(): Int {
            return mService.get()?.repeatMode ?: Player.REPEAT_MODE_OFF
        }

        override fun getAudioSessionId(): Int {
            return mService.get()?.audioSessionId ?: -1
        }

        override fun getBufferPercent(): Int {
            return mService.get()?.bufferPercent.orZero()
        }

        override fun getBufferPosition(): Long {
            return mService.get()?.bufferPos.orZero()
        }

        override fun doNotDestroyWhenActivityRecreated() {
            mService.get()?.doNotDestroyWhenActivityRecreated()
        }
    }

    companion object {
        private const val TAG = "MusicPlaybackService"

        const val PLAY_STATE_CHANGED = "dev.ragnarok.fenrir.media.music.play_state_changed"
        const val META_CHANGED = "dev.ragnarok.fenrir.media.music.meta_changed"
        const val TRACK_CHANGED = "dev.ragnarok.fenrir.media.music.track_changed"
        const val PREPARED = "dev.ragnarok.fenrir.media.music.prepared"
        const val SHUFFLE_NONE = 0
        const val SHUFFLE = 1
        const val REPEAT_MODE_CHANGED = "dev.ragnarok.fenrir.media.music.repeat_mode_changed"
        const val SHUFFLE_MODE_CHANGED = "dev.ragnarok.fenrir.media.music.shuffle_mode_changed"
        const val QUEUE_CHANGED = "dev.ragnarok.fenrir.media.music.queue_changed"
        const val REFRESH = "dev.ragnarok.fenrir.media.music.refresh"

        const val CUSTOM_COMMAND_CLOSE = "dev.ragnarok.fenrir.media.music.custom_command_close"
        const val CUSTOM_COMMAND_DISABLE_REPEAT =
            "dev.ragnarok.fenrir.media.music.custom_command_disable_repeat"
        const val CUSTOM_COMMAND_REPEAT_MODE_ONCE =
            "dev.ragnarok.fenrir.media.music.custom_command_repeat_mode_once"
        const val CUSTOM_COMMAND_REPEAT_MODE_ALL =
            "dev.ragnarok.fenrir.media.music.custom_command_repeat_mode_all"

        const val PREFS_REPEAT =
            "music_playback_repeat"
        const val PREFS_SHUFFLE =
            "music_playback_shuffle"

        const val ACTION_PLAYLIST = "start_playlist"
        const val ACTION_APPEND_PLAYLIST = "append_playlist"
        const val ACTION_SYNC_PLAYLIST = "sync_playlist"
        const val EXTRA_RESUME_IF_SAME = "resume_if_same"
        const val MAX_QUEUE_SIZE = 200
        private const val MIN_VALID_AUDIO_BYTES = 4096L

        // FENRIR-CI: полный список треков передаётся в процессе (см. pendingQueue), а НЕ через
        // Intent — иначе сотни Audio-объектов переполняют Binder-транзакцию (~1MB,
        // TransactionTooLargeException), из-за чего раньше очередь резалась окном в 200 треков
        // и шафл «случайно» крутился только внутри ~200. Теперь очередь целиком, шафл — по всем.
        @Volatile
        private var pendingQueue: List<Audio>? = null

        // FENRIR-CI: метка очереди для стартующего плейлиста (см. currentQueueId).
        @Volatile
        private var pendingQueueId: String? = null

        @Volatile
        private var pendingPositionMs: Long = 0L

        // FENRIR-CI: офлайн-«довески», ожидающие живой дозаписи в играющую очередь.
        @Volatile private var pendingSync: List<Audio>? = null
        @Volatile private var pendingSyncQueueId: String? = null
        private fun consumePendingSync(): List<Audio>? = pendingSync.also { pendingSync = null }
        private fun consumePendingSyncQueueId(): String? = pendingSyncQueueId.also { pendingSyncQueueId = null }

        @Volatile
        private var pendingAppend: List<Audio>? = null

        @Volatile
        private var pendingAppendQueueId: String? = null

        private fun consumePendingQueue(): List<Audio>? {
            val q = pendingQueue
            pendingQueue = null
            return q
        }

        private fun consumePendingQueueId(): String? {
            val q = pendingQueueId
            pendingQueueId = null
            return q
        }

        private fun consumePendingPositionMs(): Long {
            val p = pendingPositionMs
            pendingPositionMs = 0L
            return p
        }

        private fun consumePendingAppend(): List<Audio>? {
            val q = pendingAppend
            pendingAppend = null
            return q
        }

        private fun consumePendingAppendQueueId(): String? {
            val q = pendingAppendQueueId
            pendingAppendQueueId = null
            return q
        }

        @Volatile
        private var liveServiceRef: WeakReference<MusicPlaybackService>? = null

        val isActivelyPlaying: Boolean
            get() = liveServiceRef?.get()?.let {
                it.musicPlayer.isPlaying || it.musicPlayer.exoplayer.isPlaying
            } == true

        fun isLiveQueueActive(queueId: String): Boolean =
            liveServiceRef?.get()?.let {
                it.currentQueueId == queueId && it.musicPlayer.exoplayer.mediaItemCount > 0
            } == true

        fun startForPlayList(
            context: Context,
            audios: ArrayList<Audio>,
            position: Int,
            queueId: String? = null,
            startPositionMs: Long = 0L,
            resumeIfSame: Boolean = false
        ) {
            if (audios.isEmpty() && !resumeIfSame) {
                return
            }
            Logger.d(TAG, "startForPlayList, count: " + audios.size + ", position: " + position)
            // FENRIR-CI: без окна — вся очередь уходит в плеер как есть, шафл по всей библиотеке.
            pendingQueue = if (audios.isNotEmpty()) ArrayList(audios) else null
            pendingQueueId = queueId
            pendingPositionMs = startPositionMs
            val intent = Intent(context, MusicPlaybackService::class.java)
            intent.action = ACTION_PLAYLIST
            intent.putExtra(Extra.POSITION, position)
            if (resumeIfSame) {
                intent.putExtra(EXTRA_RESUME_IF_SAME, true)
            }
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (e: Throwable) {
                    PlaybackTrace.event(
                        context.applicationContext,
                        "start_playlist_failed",
                        "error" to e.javaClass.simpleName
                    )
                    Logger.e(TAG, "startForPlayList foreground failed: ${e.message}")
                }
            } catch (e: SecurityException) {
                PlaybackTrace.event(
                    context.applicationContext,
                    "start_playlist_failed",
                    "error" to e.javaClass.simpleName
                )
                Logger.e(TAG, "startForPlayList security failed: ${e.message}")
            }
        }

        // FENRIR-CI: просит сервис дозаписать офлайн-треки в уже играющую очередь.
        // Применится, только если активная очередь помечена тем же queueId (проверка
        // в appendToCurrentQueue) — иначе no-op. Вызывать только когда плеер уже играет/готовится
        // (см. AudiosPresenter.maybeAppendOfflineToLivePlayback), чтобы не поднимать сервис
        // из фона ради пустой операции.
        fun syncPlayListIfCurrent(context: Context, audios: List<Audio>, queueId: String) {
            pendingSync = ArrayList(audios)
            pendingSyncQueueId = queueId
            val intent = Intent(context, MusicPlaybackService::class.java)
            intent.action = ACTION_SYNC_PLAYLIST
            context.startService(intent)
        }

        fun appendToPlayListIfCurrent(
            context: Context,
            audios: List<Audio>,
            queueId: String
        ) {
            if (audios.isEmpty()) {
                return
            }
            pendingAppend = ArrayList(audios)
            pendingAppendQueueId = queueId
            val intent = Intent(context, MusicPlaybackService::class.java)
            intent.action = ACTION_APPEND_PLAYLIST
            context.startService(intent)
        }
    }
}
