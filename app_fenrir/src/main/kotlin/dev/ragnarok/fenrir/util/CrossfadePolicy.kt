package dev.ragnarok.fenrir.util

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * FENRIR-CI: политика предзагрузки следующего трека и плавного наложения (crossfade)
 * в конце одного трека и начале другого.
 *
 * Без Android-зависимостей: проверяется JVM-тестами ci/test-playback.py.
 */
object CrossfadePolicy {
    const val DEFAULT_CROSSFADE_MS: Long = 3_000L
    const val PRELOAD_LEAD_MS: Long = 15_000L
    const val MIN_DURATION_PADDING_MS: Long = 2_000L
    const val MIN_TRIGGER_REMAINING_MS: Long = 200L
    private const val REPEAT_MODE_ONE = 1

    fun sanitizeDurationMs(rawMs: Long): Long = rawMs.coerceIn(0L, 10_000L)

    /** Можно ли вообще применять наложение к треку с такой длительностью. */
    fun isTrackEligible(crossfadeMs: Long, durationMs: Long): Boolean =
        crossfadeMs > 0L && durationMs > crossfadeMs * 2L + MIN_DURATION_PADDING_MS

    /** Нужно ли прямо сейчас предзагружать следующий трек (за ~15 с до конца текущего). */
    fun shouldPreloadNext(
        isPlaying: Boolean,
        crossfadeMs: Long,
        repeatMode: Int,
        positionMs: Long,
        durationMs: Long,
        currentIndex: Int,
        nextIndex: Int
    ): Boolean {
        if (!isPlaying || repeatMode == REPEAT_MODE_ONE) {
            return false
        }
        if (nextIndex < 0 || nextIndex == currentIndex) {
            return false
        }
        if (!isTrackEligible(crossfadeMs, durationMs) || positionMs < 0L) {
            return false
        }
        val remainingMs = durationMs - positionMs
        return remainingMs in (MIN_TRIGGER_REMAINING_MS + 1L)..PRELOAD_LEAD_MS
    }

    /** Пора ли запускать наложение (след. трек уже готов, до конца <= crossfadeMs). */
    fun shouldTriggerCrossfade(
        isPlaying: Boolean,
        crossfadeMs: Long,
        repeatMode: Int,
        positionMs: Long,
        durationMs: Long,
        currentIndex: Int,
        nextIndex: Int,
        nextReady: Boolean
    ): Boolean {
        if (!isPlaying || !nextReady || repeatMode == REPEAT_MODE_ONE) {
            return false
        }
        if (nextIndex < 0 || nextIndex == currentIndex) {
            return false
        }
        if (!isTrackEligible(crossfadeMs, durationMs) || positionMs < 0L) {
            return false
        }
        val remainingMs = durationMs - positionMs
        return remainingMs in MIN_TRIGGER_REMAINING_MS..crossfadeMs
    }

    /** Equal-power кривая громкости (cos / sin): без провала громкости в середине наложения. */
    fun equalPowerGains(progress: Float): kotlin.Pair<Float, Float> {
        val t = progress.coerceIn(0f, 1f).toDouble()
        val angle = t * (PI / 2.0)
        val outGain = cos(angle).toFloat().coerceIn(0f, 1f)
        val inGain = sin(angle).toFloat().coerceIn(0f, 1f)
        return outGain to inGain
    }
}
