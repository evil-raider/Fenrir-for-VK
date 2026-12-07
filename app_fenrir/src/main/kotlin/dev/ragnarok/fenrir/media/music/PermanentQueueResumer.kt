package dev.ragnarok.fenrir.media.music

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import dev.ragnarok.fenrir.Includes
import dev.ragnarok.fenrir.model.Audio
import dev.ragnarok.fenrir.settings.ISettings
import dev.ragnarok.fenrir.settings.Settings
import dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy
import dev.ragnarok.fenrir.util.Logger
import dev.ragnarok.fenrir.util.MyMusicPolicy
import dev.ragnarok.fenrir.util.PersistentShuffle
import dev.ragnarok.fenrir.util.PlaybackTrace
import dev.ragnarok.fenrir.util.UnifiedPlaylist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * FENRIR-CI: запускает постоянную очередь «Моя музыка+оффлайн» с места последней остановки
 * без необходимости открывать вкладку AudiosFragment — идентично кнопке Play на вкладке
 * «Моя музыка+оффлайн» (см. AudiosPresenter.resumePermanentQueue).
 */
internal object PermanentQueueResumer {
    private const val TAG = "PermanentQueueResumer"
    private const val RESUME_WAKE_LOCK_MS = 10_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @SuppressLint("WakelockTimeout")
    fun resumeMyMusicQueue(context: Context) {
        val appContext = context.applicationContext
        val accountId = Settings.get().accounts().current
        if (accountId != ISettings.IAccountsSettings.INVALID_ID) {
            val queueId = MyMusicPolicy.myAudioQueueId(accountId)
            // Быстрый путь: в живом сервисе уже загружена постоянная очередь «Моей музыки».
            if (MusicPlaybackService.isLiveQueueActive(queueId)) {
                PlaybackTrace.event(appContext, "bt_resume_live_queue", "source" to PlaybackTrace.token(queueId))
                MusicPlaybackService.startForPlayList(
                    appContext,
                    ArrayList(),
                    0,
                    queueId,
                    startPositionMs = 0L,
                    resumeIfSame = true
                )
                return
            }
        }

        val wakeLock = try {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager?)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fenrir:PermanentQueueResumer")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(RESUME_WAKE_LOCK_MS)
                }
        } catch (_: Throwable) {
            null
        }

        scope.launch {
            try {
                val saved = PlaybackResumeStore.loadSnapshot(appContext)
                if (accountId == ISettings.IAccountsSettings.INVALID_ID) {
                    if (saved != null && saved.audios.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            MusicPlaybackService.startForPlayList(
                                appContext,
                                ArrayList(saved.audios),
                                saved.index,
                                saved.queueId,
                                startPositionMs = saved.positionMs,
                                resumeIfSame = true
                            )
                        }
                    }
                    return@launch
                }

                val queueId = MyMusicPolicy.myAudioQueueId(accountId)
                val src = PlaybackResumeStore.loadSourceState(appContext, queueId)

                // Собираем локальный снимок «Моей музыки+оффлайн» так же, как AudiosPresenter:
                // если на диске уже лежит свежий снимок именно этой очереди с целевым треком —
                // используем его сразу без лишнего скана папок; иначе читаем кэш VK + локальные файлы.
                val targetKey = src?.shuffleKey
                val savedMatchesMyMusic = saved != null &&
                    saved.queueId == queueId &&
                    saved.audios.isNotEmpty() &&
                    (targetKey == null || saved.audios.any { PersistentShuffle.keyOf(it) == targetKey })

                val primaryList: List<Audio> = if (savedMatchesMyMusic) {
                    saved.audios
                } else {
                    val vk = try {
                        Includes.stores.tempStore().getAudiosAll(accountId).first()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    val extras = try {
                        UnifiedPlaylist.appendLocalOnly(accountId, vk).first()
                    } catch (_: Throwable) {
                        UnifiedPlaylist.cachedLocalExtras(vk)
                    }
                    ArrayList<Audio>(vk.size + extras.size).apply {
                        addAll(vk)
                        addAll(extras)
                    }
                }

                val plan = BluetoothAutoPlayPolicy.resolvePermanentQueueStart(
                    queueId = queueId,
                    primaryList = primaryList,
                    savedQueueId = saved?.queueId,
                    savedAudios = saved?.audios,
                    savedIndex = saved?.index ?: 0,
                    savedPositionMs = saved?.positionMs ?: 0L,
                    sourceShuffleKey = src?.shuffleKey,
                    sourcePositionMs = src?.positionMs,
                    keyOf = PersistentShuffle::keyOf
                )

                val finalAudios: ArrayList<Audio>
                val finalIndex: Int
                val finalPosMs: Long
                val finalQueueId: String?
                if (plan.audios.isNotEmpty()) {
                    finalAudios = ArrayList(plan.audios)
                    finalIndex = plan.startIndex
                    finalPosMs = plan.startPositionMs
                    finalQueueId = plan.queueId
                } else if (saved != null && saved.audios.isNotEmpty()) {
                    finalAudios = ArrayList(saved.audios)
                    finalIndex = saved.index
                    finalPosMs = saved.positionMs
                    finalQueueId = saved.queueId
                } else {
                    PlaybackTrace.event(appContext, "bt_resume_empty")
                    return@launch
                }

                PlaybackTrace.event(
                    appContext,
                    "bt_resume_start",
                    "source" to PlaybackTrace.token(finalQueueId),
                    "size" to finalAudios.size,
                    "index" to finalIndex,
                    "posMs" to finalPosMs
                )
                withContext(Dispatchers.Main) {
                    MusicPlaybackService.startForPlayList(
                        appContext,
                        finalAudios,
                        finalIndex,
                        finalQueueId,
                        startPositionMs = finalPosMs,
                        resumeIfSame = true
                    )
                }
            } catch (t: Throwable) {
                PlaybackTrace.event(appContext, "bt_resume_failed", "error" to t.javaClass.simpleName)
                Logger.e(TAG, "resumeMyMusicQueue failed: ${t.message}")
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }
}
