package dev.ragnarok.fenrir.media.music

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.ragnarok.fenrir.R
import dev.ragnarok.fenrir.settings.Settings
import dev.ragnarok.fenrir.settings.theme.ThemesController
import dev.ragnarok.fenrir.util.AppPerms
import dev.ragnarok.fenrir.util.BluetoothAutoPlayPolicy
import dev.ragnarok.fenrir.util.Logger
import dev.ragnarok.fenrir.util.PlaybackTrace
import dev.ragnarok.fenrir.util.Utils
import java.lang.ref.WeakReference
import kotlin.math.min

/**
 * FENRIR-CI: всплывающее окно «Запустить проигрывание?» при подключении Bluetooth-гарнитуры.
 *
 * Показывается как системный overlay (TYPE_APPLICATION_OVERLAY поверх любого экрана, без
 * создания уведомления в шторке) либо как оверлей поверх активного окна Fenrir, если
 * приложение сейчас открыто, а право «Поверх других окон» ещё не выдано.
 *
 * Таймер — 4 секунды: по истечении (или по нажатию «Да») запускает постоянную очередь
 * «Моя музыка+оффлайн» через [PermanentQueueResumer]; по нажатию «Нет», смахиванию вверх
 * или отключению гарнитуры — закрывается и отменяет запуск.
 */
object BluetoothAutoPlayPrompt {
    private const val TAG = "BluetoothAutoPlayPrompt"
    private const val TICK_INTERVAL_MS = 40L
    private const val WAKE_LOCK_TIMEOUT_MS = 6_000L
    private const val MAX_CARD_WIDTH_DP = 420f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gate = BluetoothAutoPlayPolicy.PromptGate()

    @Volatile
    private var resumedActivityRef: WeakReference<Activity>? = null

    private var activeSession: ActiveOverlay? = null

    private class ActiveOverlay(
        val token: Long,
        val rootView: View?,
        val cardView: View?,
        val windowManager: WindowManager?,
        val hostDecorView: WeakReference<ViewGroup>?,
        val wakeLock: PowerManager.WakeLock?,
        var tickRunnable: Runnable? = null
    )

    fun installActivityTracker(application: Application) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                }
                // Если оверлей был прикреплён к decorView этой Activity (без права поверх окон),
                // закрываем его при уходе с экрана, чтобы таймер не сработал вслепую.
                mainHandler.post {
                    val session = activeSession ?: return@post
                    if (session.windowManager == null &&
                        session.hostDecorView?.get() === activity.window?.decorView
                    ) {
                        cancelOnMain(activity.applicationContext, session.token, "activity_paused")
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                }
            }
        })
    }

    fun onBluetoothHeadsetConnected(context: Context, deviceName: String?, source: String) {
        val appContext = context.applicationContext
        val enabled = Settings.get().main().isBluetoothAutoPlayPrompt
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
        val alreadyPlaying = MusicPlaybackService.isActivelyPlaying ||
            (audioManager?.isMusicActive == true)
        val inCall = audioManager != null && audioManager.mode != AudioManager.MODE_NORMAL

        val token = gate.tryBegin(
            nowMs = SystemClock.elapsedRealtime(),
            enabled = enabled,
            alreadyPlaying = alreadyPlaying,
            inCall = inCall
        )
        if (token == null) {
            PlaybackTrace.event(
                appContext,
                "bt_prompt_ignored",
                "source" to source,
                "enabled" to enabled,
                "playing" to alreadyPlaying,
                "inCall" to inCall,
                "active" to gate.isActive()
            )
            return
        }

        val cleanName = deviceName?.trim()?.takeIf { it.isNotEmpty() }
        mainHandler.post {
            showPromptOnMain(appContext, token, cleanName, source)
        }
    }

    fun onBluetoothHeadsetDisconnected(context: Context, source: String) {
        val appContext = context.applicationContext
        val cancelledToken = gate.onDisconnected()
        if (cancelledToken != null) {
            PlaybackTrace.event(appContext, "bt_prompt_cancelled_disconnect", "source" to source)
            mainHandler.post {
                dismissSessionOnMain(cancelledToken, animate = true)
            }
        }
    }

    private fun showPromptOnMain(
        appContext: Context,
        token: Long,
        deviceName: String?,
        source: String
    ) {
        if (!gate.isActive()) {
            return
        }
        val canOverlay = AppPerms.hasOverlayPermission(appContext)
        val foregroundActivity = resumedActivityRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed && it.window?.decorView != null
        }

        if (!canOverlay && foregroundActivity == null) {
            gate.abort(token)
            PlaybackTrace.event(
                appContext,
                "bt_prompt_skipped",
                "source" to source,
                "reason" to "no_overlay_permission"
            )
            return
        }

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager?
        val screenInteractive = powerManager?.isInteractive != false
        val wakeLock = acquireShortWakeLock(powerManager)

        var attachedRoot: View? = null
        var attachedCard: View? = null
        var attachedWm: WindowManager? = null
        var attachedDecor: WeakReference<ViewGroup>? = null
        var subtitleView: TextView? = null
        var progressView: LinearProgressIndicator? = null
        var yesButton: MaterialButton? = null

        val themedContext = if (canOverlay) {
            buildThemedOverlayContext(appContext)
        } else {
            foregroundActivity!!
        }

        try {
            val inflated = LayoutInflater.from(themedContext)
                .inflate(R.layout.overlay_bluetooth_autoplay, null, false)
            val card = inflated.findViewById<View>(R.id.bt_prompt_card)
            subtitleView = inflated.findViewById(R.id.bt_prompt_subtitle)
            progressView = inflated.findViewById(R.id.bt_prompt_progress)
            val noButton = inflated.findViewById<MaterialButton>(R.id.bt_prompt_no)
            yesButton = inflated.findViewById(R.id.bt_prompt_yes)

            // Ограничиваем ширину карточки на широких экранах/планшетах.
            val maxCardPx = (MAX_CARD_WIDTH_DP * themedContext.resources.displayMetrics.density).toInt()
            val screenWidthPx = themedContext.resources.displayMetrics.widthPixels
            val sidePadPx = (24f * themedContext.resources.displayMetrics.density).toInt()
            if (screenWidthPx - sidePadPx > maxCardPx) {
                (card.layoutParams as? FrameLayout.LayoutParams)?.width = maxCardPx
            }

            noButton.setOnClickListener {
                cancelOnMain(appContext, token, "no_button")
            }
            yesButton.setOnClickListener {
                confirmAndPlayOnMain(appContext, token, "yes_button")
            }
            installSwipeUpToDismiss(card) {
                cancelOnMain(appContext, token, "swipe_up")
            }

            if (canOverlay) {
                val wm = resolveOverlayWindowManager(appContext)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = statusBarHeightPx(appContext)
                }
                wm.addView(inflated, params)
                attachedWm = wm
                attachedRoot = inflated
                attachedCard = card
            } else {
                val decor = foregroundActivity!!.window.decorView as ViewGroup
                val topInset = statusBarHeightPx(foregroundActivity)
                inflated.setPadding(
                    inflated.paddingLeft,
                    inflated.paddingTop + topInset,
                    inflated.paddingRight,
                    inflated.paddingBottom
                )
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                )
                decor.addView(inflated, lp)
                attachedDecor = WeakReference(decor)
                attachedRoot = inflated
                attachedCard = card
            }

            // Плавное появление сверху.
            card.alpha = 0f
            card.translationY = -48f * themedContext.resources.displayMetrics.density
            card.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } catch (e: Throwable) {
            Logger.e(TAG, "Failed to attach Bluetooth overlay: ${e.message}")
            PlaybackTrace.event(
                appContext,
                "bt_prompt_attach_failed",
                "error" to e.javaClass.simpleName,
                "interactive" to screenInteractive
            )
            // Если экран включён и окно не удалось показать — не запускаем музыку вслепую.
            if (screenInteractive) {
                releaseWakeLock(wakeLock)
                gate.abort(token)
                return
            }
        }

        val session = ActiveOverlay(
            token = token,
            rootView = attachedRoot,
            cardView = attachedCard,
            windowManager = attachedWm,
            hostDecorView = attachedDecor,
            wakeLock = wakeLock
        )
        activeSession = session

        val deadlineMs = SystemClock.elapsedRealtime() + BluetoothAutoPlayPolicy.COUNTDOWN_MS
        val yesLabel = themedContext.getString(R.string.button_yes)

        val tick = object : Runnable {
            override fun run() {
                if (activeSession?.token != token) {
                    return
                }
                val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
                val seconds = BluetoothAutoPlayPolicy.remainingSecondsCeil(remainingMs)
                if (remainingMs <= 0L) {
                    confirmAndPlayOnMain(appContext, token, "timeout")
                    return
                }
                val progress = ((remainingMs.toDouble() / BluetoothAutoPlayPolicy.COUNTDOWN_MS.toDouble()) * 1000.0)
                    .toInt()
                    .coerceIn(0, 1000)
                progressView?.progress = progress
                subtitleView?.text = if (deviceName != null) {
                    themedContext.getString(
                        R.string.bluetooth_autoplay_prompt_countdown_device,
                        deviceName,
                        seconds
                    )
                } else {
                    themedContext.getString(
                        R.string.bluetooth_autoplay_prompt_countdown,
                        seconds
                    )
                }
                yesButton?.text = themedContext.getString(
                    R.string.bluetooth_autoplay_prompt_yes_countdown,
                    yesLabel,
                    seconds
                )
                mainHandler.postDelayed(this, min(TICK_INTERVAL_MS, remainingMs))
            }
        }
        session.tickRunnable = tick
        PlaybackTrace.event(
            appContext,
            "bt_prompt_shown",
            "source" to source,
            "mode" to if (attachedWm != null) "system_overlay" else if (attachedDecor != null) "app_overlay" else "screen_off_timer",
            "interactive" to screenInteractive
        )
        tick.run()
    }

    private fun confirmAndPlayOnMain(appContext: Context, token: Long, reason: String) {
        if (!gate.finish(token)) {
            return
        }
        PlaybackTrace.event(appContext, "bt_prompt_confirmed", "reason" to reason)
        dismissSessionOnMain(token, animate = true)
        PermanentQueueResumer.resumeMyMusicQueue(appContext)
    }

    private fun cancelOnMain(appContext: Context, token: Long, reason: String) {
        if (!gate.finish(token)) {
            return
        }
        PlaybackTrace.event(appContext, "bt_prompt_cancelled", "reason" to reason)
        dismissSessionOnMain(token, animate = true)
    }

    private fun dismissSessionOnMain(token: Long, animate: Boolean) {
        val session = activeSession ?: return
        if (session.token != token) {
            return
        }
        activeSession = null
        session.tickRunnable?.let { mainHandler.removeCallbacks(it) }
        session.tickRunnable = null
        releaseWakeLock(session.wakeLock)
        detachOverlayView(session, animate)
    }

    private fun detachOverlayView(session: ActiveOverlay, animate: Boolean) {
        val root = session.rootView ?: return
        val card = session.cardView
        val removeNow = {
            try {
                if (session.windowManager != null) {
                    if (root.isAttachedToWindow) {
                        session.windowManager.removeViewImmediate(root)
                    }
                } else {
                    session.hostDecorView?.get()?.removeView(root)
                }
            } catch (_: Throwable) {
            }
        }
        if (animate && card != null && root.isAttachedToWindow) {
            card.animate()
                .alpha(0f)
                .translationY(-48f * root.resources.displayMetrics.density)
                .setDuration(150L)
                .withEndAction { removeNow() }
                .start()
        } else {
            removeNow()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installSwipeUpToDismiss(card: View, onDismiss: () -> Unit) {
        var downY = 0f
        var dragging = false
        val thresholdPx = 36f * card.resources.displayMetrics.density
        card.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    dragging = false
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    if (dy < -8f) {
                        dragging = true
                        v.translationY = dy
                        v.alpha = (1f + dy / (thresholdPx * 2.5f)).coerceIn(0.3f, 1f)
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        false
                    } else {
                        val dy = event.rawY - downY
                        if (dy < -thresholdPx) {
                            onDismiss()
                        } else {
                            v.animate().translationY(0f).alpha(1f).setDuration(120L).start()
                        }
                        dragging = false
                        true
                    }
                }

                else -> false
            }
        }
    }

    private fun buildThemedOverlayContext(appContext: Context): Context {
        val localized = Utils.updateActivityContext(appContext)
        val dark = Settings.get().ui().isDarkModeEnabled(localized)
        val config = Configuration(localized.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val nightContext = localized.createConfigurationContext(config)
        return ContextThemeWrapper(nightContext, ThemesController.currentStyle())
    }

    private fun resolveOverlayWindowManager(appContext: Context): WindowManager {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager?
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    val windowContext = appContext
                        .createDisplayContext(display)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                    val wm = windowContext.getSystemService(WindowManager::class.java)
                    if (wm != null) {
                        return wm
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    private fun statusBarHeightPx(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val bar = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        val extra = (6f * context.resources.displayMetrics.density).toInt()
        return bar + extra
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireShortWakeLock(powerManager: PowerManager?): PowerManager.WakeLock? {
        return try {
            powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "fenrir:BluetoothAutoPlayPrompt"
            )?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        } catch (_: Throwable) {
        }
    }
}
