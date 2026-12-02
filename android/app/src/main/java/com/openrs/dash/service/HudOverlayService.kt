package com.openrs.dash.service

import com.openrs.dash.ui.units.boostUnitText
import com.openrs.dash.ui.units.tempUnitText
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.res.Resources
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.R
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.tempAvail
import com.openrs.dash.ui.UserPrefsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

/**
 * Floating HUD overlay that shows boost, RPM, and oil temp on top of any app.
 *
 * Designed for track-day use when running a separate navigation app.
 * Piggybacks on [CanDataService]'s existing foreground notification rather
 * than starting its own — keeps the overlay lightweight.
 */
class HudOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var boostTv: TextView
    private lateinit var rpmTv: TextView
    private lateinit var oilTv: TextView
    private lateinit var demoTv: TextView

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /**
         * True when the overlay window was added. False with no permission ([addWindow] is not called then) or when
         * the window manager refuses the window (permission revoked between the check and the call).
         */
        internal fun mayStart(permitted: Boolean, addWindow: () -> Unit): Boolean {
            if (!permitted) return false
            return try { addWindow(); true }
            catch (_: WindowManager.BadTokenException) { false }
            catch (_: SecurityException) { false }
        }

        /**
         * The oil temperature text: the reading only while it is current by the app's one rule for a temperature
         * (`tempAvail`: received, at most 60 s old, link up), else "---" (#723).
         */
        internal fun oilText(vs: com.openrs.dash.data.VehicleState, p: UserPrefs, nowMs: Long): String =
            if (vs.tempAvail(vs.oilTempC, "oilTempC", nowMs) == com.openrs.dash.ui.TempAvail.AVAILABLE) p.displayTemp(vs.oilTempC)
            else "---"

        /**
         * The HUD's first frame (boost, RPM, oil), before any state arrives: placeholders with the chosen boost and
         * temperature units (#464 row 13), never a bare "°".
         */
        internal fun startLines(res: Resources, p: UserPrefs): Triple<String, String, String> = Triple(
            res.getString(R.string.hud_boost, "---", p.boostUnitText),
            res.getString(R.string.hud_rpm_none),
            res.getString(R.string.hud_oil, "---", p.tempUnitText),
        )
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        // The system restarts this service after it killed the process; the permission may have been taken away since
        // (#723). Without it, or when the window is refused, there is no HUD: stop, never crash the process at start.
        if (!mayStart(android.provider.Settings.canDrawOverlays(this)) { createOverlay() }) { stopSelf(); return }
        startUpdating()
    }

    override fun onDestroy() {
        scope.cancel()
        overlayView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        overlayView = null
        super.onDestroy()
    }

    // ── Overlay construction ─────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlay() {
        val dp = { value: Float ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
        }

        val mono: Typeface = ResourcesCompat.getFont(this, R.font.jetbrains_mono_regular)
            ?: Typeface.MONOSPACE

        // ── Background shape ─────────────────────────────────────────────
        val bg = GradientDrawable().apply {
            setColor(0xE005070A.toInt())                     // semi-transparent dark
            setStroke(dp(1f), 0xFF162030.toInt())             // border
            cornerRadius = dp(8f).toFloat()
        }

        // ── Root container ───────────────────────────────────────────────
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(dp(10f), dp(6f), dp(10f), dp(8f))
        }

        // ── Close button row (+ DEMO tag: simulated values must never pass for real) ─
        val closeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        demoTv = TextView(this).apply {
            text = getString(R.string.hud_demo)
            setTextColor(0xFFFFCC00.toInt())               // Warn — matches the in-app DEMO badge
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(mono, Typeface.BOLD)
            visibility = View.GONE
        }
        closeRow.addView(demoTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = TextView(this).apply {
            text = "\u2715"  // ✕
            setTextColor(0xFF547A96.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = mono
            setPadding(dp(6f), 0, 0, 0)
            setOnClickListener { stopSelf() }
        }
        closeRow.addView(closeBtn)
        root.addView(closeRow)

        // ── Data rows ────────────────────────────────────────────────────
        fun makeLabel(initialText: String): TextView = TextView(this).apply {
            text = initialText
            setTextColor(0xFFE8F4FF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = mono
            includeFontPadding = false
        }

        // The first frame already speaks the chosen units (#464); the collector below refreshes them.
        val (boostStart, rpmStart, oilStart) = startLines(resources, UserPrefsStore.prefs.value)
        boostTv = makeLabel(boostStart)
        rpmTv   = makeLabel(rpmStart)
        oilTv   = makeLabel(oilStart)

        root.addView(boostTv)
        root.addView(rpmTv)
        root.addView(oilTv)

        // ── WindowManager params ─────────────────────────────────────────
        val params = WindowManager.LayoutParams(
            dp(160f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16f)
            y = dp(80f)
        }

        // ── Drag support ─────────────────────────────────────────────────
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(root, params)
        overlayView = root
    }

    // ── Live data feed ───────────────────────────────────────────────────────

    private fun startUpdating() {
        scope.launch {
            // A 1 s tick re-renders with the latest state, so a stalled link ages boost out (#207) even when no
            // new VehicleState arrives
            val tick = kotlinx.coroutines.flow.flow { while (true) { emit(Unit); delay(1_000L) } }
            combine(
                OpenRSDashApp.instance.vehicleState,
                UserPrefsStore.prefs,
                tick
            ) { vs, prefs, _ -> vs to prefs }
                .collect { (vs, prefs) ->
                    demoTv.visibility = if (com.openrs.dash.demo.DemoMode.isActive) View.VISIBLE else View.GONE

                    // Boost — respect user's preferred unit. Disconnected: last values are
                    // frozen, so show the same "---" placeholder as a missing oil temp.
                    // The live gauge (#207), BOOST: TIP only, no fresh TIP → "---" (re-evaluated every second as well)
                    val boost = com.openrs.dash.data.BoostSession.gauge(vs, System.currentTimeMillis())
                    val bUnit = prefs.displayGauge(0.0).second
                    val bVal = boost.gaugeKpa?.takeIf { vs.isConnected }?.let { prefs.displayGauge(it).first } ?: "---"
                    boostTv.text = getString(R.string.hud_boost, bVal, bUnit)

                    // RPM
                    rpmTv.text = if (vs.isConnected) getString(R.string.hud_rpm, vs.rpm.toInt())
                                 else getString(R.string.hud_rpm_none)

                    // Oil temp — respect user's preferred unit
                    oilTv.text = getString(R.string.hud_oil, oilText(vs, prefs, System.currentTimeMillis()), prefs.tempLabel)

                    delay(250) // throttle to ~4 Hz
                }
        }
    }
}
