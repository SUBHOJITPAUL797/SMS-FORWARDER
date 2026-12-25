package com.example.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.example.R
import com.example.data.datastore.UserPreferencesRepository

object FloatingOtpManager {

    private const val TAG = "FloatingOtpManager"
    const val DEFAULT_DURATION_SECONDS = UserPreferencesRepository.DEFAULT_FLOATING_OTP_DURATION_SECONDS
    const val MIN_DURATION_SECONDS = UserPreferencesRepository.MIN_FLOATING_OTP_DURATION_SECONDS
    const val MAX_DURATION_SECONDS = UserPreferencesRepository.MAX_FLOATING_OTP_DURATION_SECONDS

    private sealed interface OverlayState {
        data object Idle : OverlayState
        data class Showing(
            val sessionToken: Long,
            val view: View,
            val autoDismissRunnable: Runnable,
            val countdownRunnable: Runnable,
            val remainingSeconds: Int
        ) : OverlayState
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayState: OverlayState = OverlayState.Idle
    private var nextSessionToken: Long = 1L

    /**
     * Checks whether the SYSTEM_ALERT_WINDOW permission is granted.
     */
    fun canDrawOverlays(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    /**
     * Opens Android's system "Display over other apps" settings page for this app.
     */
    fun openOverlaySettings(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open overlay settings with package URI, falling back", e)
            try {
                val fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(fallbackIntent)
            } catch (ex: Exception) {
                Log.e(TAG, "Could not open overlay settings", ex)
            }
        }
    }

    /**
     * Displays the Truecaller-styled floating OTP card on top of other apps.
     *
     * Tapping outside the popup (e.g., while typing the OTP into another app) does NOT dismiss it.
     * It closes early ONLY via the Close (✕) button or COPY OTP button, or automatically after
     * [durationSeconds] seconds (default 15s, user-configurable 5..60s).
     */
    fun showFloatingOtp(
        context: Context,
        sender: String,
        otp: String,
        formattedOtp: String,
        timeString: String = "SMS · Just now",
        durationSeconds: Int = DEFAULT_DURATION_SECONDS
    ) {
        if (!canDrawOverlays(context)) {
            Log.d(TAG, "Cannot show floating OTP: overlay permission not granted")
            return
        }

        val clampedDuration = durationSeconds.coerceIn(MIN_DURATION_SECONDS, MAX_DURATION_SECONDS)

        mainHandler.post {
            try {
                // Synchronously clean up any prior overlay on the main thread
                dismissInternal()

                val appContext = context.applicationContext
                val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    ?: return@post

                val inflater = LayoutInflater.from(appContext)
                val view = inflater.inflate(R.layout.layout_floating_otp, null)

                val tvInitial = view.findViewById<TextView>(R.id.tv_floating_initial)
                val tvSender = view.findViewById<TextView>(R.id.tv_floating_sender)
                val tvTime = view.findViewById<TextView>(R.id.tv_floating_time)
                val tvOtp = view.findViewById<TextView>(R.id.tv_floating_otp)
                val btnClose = view.findViewById<View>(R.id.btn_floating_close)
                val btnCopy = view.findViewById<View>(R.id.btn_floating_copy)
                val cardLayout = view.findViewById<View>(R.id.floating_card)

                // 1. Configure Header & Sender details
                val cleanSender = sender.ifBlank { "SMS Bridge" }
                tvSender.text = cleanSender
                tvInitial.text = cleanSender.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "S"
                tvTime.text = "${clampedDuration}s"
                tvTime.contentDescription = "Closes automatically in $clampedDuration seconds"

                // 2. Configure OTP display
                tvOtp.text = formattedOtp.ifBlank { otp }

                // 3. Explicit actions ONLY — tapping outside/elsewhere on screen NEVER dismisses
                btnClose.setOnClickListener {
                    dismiss()
                }

                btnCopy.setOnClickListener {
                    copyToClipboard(appContext, otp)
                    showToast(appContext, "Copied OTP: $otp")
                    dismiss()
                }

                // Consume taps on the card body safely so they don't fall through unexpectedly
                cardLayout.setOnClickListener { }

                // 4. WindowManager Layout Parameters
                // IMPORTANT: Do NOT set FLAG_WATCH_OUTSIDE_TOUCH — touches outside the card go straight
                // to the underlying app (so the user can tap OTP fields & type while reading the popup).
                val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val density = appContext.resources.displayMetrics.density
                val topMarginPx = (36 * density).toInt()

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    layoutType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = topMarginPx
                    windowAnimations = android.R.style.Animation_Dialog
                }

                val sessionToken = nextSessionToken++
                val autoDismissRunnable = Runnable {
                    val active = overlayState as? OverlayState.Showing
                    if (active != null && active.sessionToken == sessionToken) {
                        dismissInternal()
                    }
                }

                val countdownRunnable = object : Runnable {
                    override fun run() {
                        val active = overlayState as? OverlayState.Showing ?: return
                        if (active.sessionToken != sessionToken) return
                        val nextRemaining = (active.remainingSeconds - 1).coerceAtLeast(0)
                        overlayState = active.copy(remainingSeconds = nextRemaining)
                        tvTime.text = "${nextRemaining}s"
                        tvTime.contentDescription = "Closes automatically in $nextRemaining seconds"
                        if (nextRemaining > 0) {
                            mainHandler.postDelayed(this, 1_000L)
                        }
                    }
                }

                windowManager.addView(view, params)
                overlayState = OverlayState.Showing(
                    sessionToken = sessionToken,
                    view = view,
                    autoDismissRunnable = autoDismissRunnable,
                    countdownRunnable = countdownRunnable,
                    remainingSeconds = clampedDuration
                )
                mainHandler.postDelayed(autoDismissRunnable, clampedDuration * 1_000L)
                mainHandler.postDelayed(countdownRunnable, 1_000L)

                Log.d(TAG, "Floating OTP overlay shown for sender=$cleanSender, duration=${clampedDuration}s, baseTime=$timeString")
            } catch (e: Exception) {
                Log.e(TAG, "Error displaying floating OTP window", e)
            }
        }
    }

    /**
     * Safely dismisses the currently showing floating window.
     */
    fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal()
        } else {
            mainHandler.post { dismissInternal() }
        }
    }

    private fun dismissInternal() {
        val current = overlayState as? OverlayState.Showing ?: return
        overlayState = OverlayState.Idle
        mainHandler.removeCallbacks(current.autoDismissRunnable)
        mainHandler.removeCallbacks(current.countdownRunnable)

        val view = current.view
        try {
            val windowManager = view.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (view.isAttachedToWindow) {
                windowManager?.removeViewImmediate(view)
            } else if (view.windowToken != null) {
                windowManager?.removeView(view)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error removing floating overlay view", e)
        }
    }

    private fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = ClipData.newPlainText("OTP", text)
        clipboard?.setPrimaryClip(clip)
    }

    private fun showToast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
