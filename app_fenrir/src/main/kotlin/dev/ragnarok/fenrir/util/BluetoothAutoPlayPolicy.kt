package dev.ragnarok.fenrir.util

/**
 * FENRIR-CI: логика всплывающего запроса «Запустить проигрывание?» при подключении
 * Bluetooth-гарнитуры и выбор стартовой точки постоянной очереди «Моя музыка+оффлайн».
 *
 * Без Android-зависимостей: проверяется JVM-тестами ci/test-playback.py.
 */
object BluetoothAutoPlayPolicy {
    const val COUNTDOWN_MS: Long = 4_000L
    const val RECONNECT_DEBOUNCE_MS: Long = 10_000L

    /** Оставшиеся секунды таймера для отображения пользователю (4..1, 0 по истечении). */
    fun remainingSecondsCeil(remainingMs: Long): Int {
        if (remainingMs <= 0L) {
            return 0
        }
        return ((remainingMs + 999L) / 1000L).toInt()
    }

    /**
     * Защита от дублей и гонок показа окна:
     *  - при подключении гарнитуры Android обычно шлёт несколько событий подряд (A2DP broadcast,
     *    LE Audio broadcast, AudioDeviceCallback) — показываем окно ровно один раз;
     *  - если плеер уже играет или идёт звонок — окно не показываем;
     *  - при нажатии «Да» / «Нет» / истечении таймера срабатывает только первое завершение
     *    текущего поколения (single-shot);
     *  - при отключении гарнитуры сбрасываем окно дебаунса и отменяем активный таймер.
     */
    class PromptGate(private val debounceMs: Long = RECONNECT_DEBOUNCE_MS) {
        private var active = false
        private var generation = 0L
        private var lastTriggeredAtMs = 0L

        @Synchronized
        fun isActive(): Boolean = active

        @Synchronized
        fun tryBegin(
            nowMs: Long,
            enabled: Boolean,
            alreadyPlaying: Boolean,
            inCall: Boolean
        ): Long? {
            if (!enabled || alreadyPlaying || inCall || active) {
                return null
            }
            if (lastTriggeredAtMs > 0L && nowMs >= lastTriggeredAtMs && nowMs - lastTriggeredAtMs < debounceMs) {
                return null
            }
            active = true
            lastTriggeredAtMs = nowMs
            generation += 1L
            return generation
        }

        /**
         * Помечает текущее всплывающее окно завершённым (кнопка «Да», «Нет» или таймаут).
         * Возвращает true только один раз для активного поколения.
         */
        @Synchronized
        fun finish(token: Long): Boolean {
            if (!active || token != generation) {
                return false
            }
            active = false
            return true
        }

        /**
         * Отключение Bluetooth-гарнитуры: сбрасывает дебаунс, чтобы повторное подключение
         * снова показало окно, и возвращает поколение активного окна, если его нужно отменить.
         */
        @Synchronized
        fun onDisconnected(): Long? {
            lastTriggeredAtMs = 0L
            if (!active) {
                return null
            }
            active = false
            return generation
        }

        /** Отмена без сброса дебаунса (например, окно не удалось показать из-за отсутствия прав). */
        @Synchronized
        fun abort(token: Long) {
            if (active && token == generation) {
                active = false
                lastTriggeredAtMs = 0L
            }
        }
    }

    class PermanentQueuePlan<T>(
        val audios: List<T>,
        val startIndex: Int,
        val startPositionMs: Long,
        val queueId: String?
    )

    /**
     * Общий выбор списка, трека и позиции для кнопки продолжения постоянной очереди
     * «Моя музыка+оффлайн» и автозапуска по таймеру Bluetooth-гарнитуры.
     */
    fun <T> resolvePermanentQueueStart(
        queueId: String,
        primaryList: List<T>,
        savedQueueId: String?,
        savedAudios: List<T>?,
        savedIndex: Int,
        savedPositionMs: Long,
        sourceShuffleKey: String?,
        sourcePositionMs: Long?,
        keyOf: (T) -> String
    ): PermanentQueuePlan<T> {
        val savedForQueue = if (savedQueueId == queueId && !savedAudios.isNullOrEmpty()) {
            savedAudios
        } else {
            null
        }
        val targetKey = sourceShuffleKey
            ?: savedForQueue?.getOrNull(savedIndex)?.let(keyOf)
        val targetPosMs = (sourcePositionMs
            ?: if (savedForQueue != null) savedPositionMs else 0L).coerceAtLeast(0L)

        val targetList: List<T> = when {
            primaryList.isNotEmpty() && (
                targetKey == null ||
                    primaryList.any { keyOf(it) == targetKey } ||
                    savedForQueue == null ||
                    savedForQueue.none { keyOf(it) == targetKey }
                ) -> primaryList

            savedForQueue != null -> savedForQueue
            else -> emptyList()
        }

        val foundIndex = if (targetKey != null && targetList.isNotEmpty()) {
            targetList.indexOfFirst { keyOf(it) == targetKey }
        } else {
            -1
        }
        val startIndex = if (foundIndex >= 0) foundIndex else 0
        val startPosMs = if (foundIndex >= 0) targetPosMs else 0L
        return PermanentQueuePlan(targetList, startIndex, startPosMs, queueId)
    }
}
