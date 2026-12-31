package com.bonnenuit.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableString
import android.text.style.RelativeSizeSpan
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Service au premier plan : compte à rebours, baisse progressive du volume de la Chromecast
 * et bulle flottante (avec ses 4 sous-boutons) affichée par-dessus les autres applis.
 */
class SleepTimerService : Service() {

    companion object {
        const val ACTION_START = "com.bonnenuit.cast.START"
        const val ACTION_FINISH = "com.bonnenuit.cast.FINISH"
        const val ACTION_OPEN = "com.bonnenuit.cast.OPEN"
        const val EXTRA_ROTATION = "rotation"

        @Volatile var instance: SleepTimerService? = null
        @Volatile var remaining = 25 * 60.0      // secondes restantes
        @Volatile var running = false
        @Volatile var stopCast = true            // à la fin : arrêter la diffusion sur la Chromecast
        @Volatile var deviceHost = ""            // Chromecast choisie
        @Volatile var devicePort = 8009
        @Volatile var deviceName = ""
        @Volatile var castId = ""
        @Volatile var volumePct = -1             // volume actuel de la Chromecast (%), -1 = inconnu
        @Volatile var linkOk = false             // connecté à la Chromecast
        @Volatile var linkFailures = 0
        @Volatile var appInForeground = false    // écran Bonne Nuit visible : pas de bulle

        fun mins(seconds: Double): Int = max(0, ceil(seconds / 60.0).toInt())
    }

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var wm: WindowManager
    private lateinit var root: FrameLayout
    private lateinit var bubble: TextView
    private lateinit var subs: List<TextView>      // ordre : Quitter, Menu, +5
    private lateinit var lp: WindowManager.LayoutParams

    private var cS = 0                              // taille de la bulle (px)
    private var eS = 0                              // taille du plus grand sous-bouton, +5 (px)
    private var cx = 0                              // centre de la bulle (px écran)
    private var cy = 0
    private var expanded = false
    private var bubbleShown = false
    private var attached = false
    private var natX = 0                         // centre de la bulle dans le repère naturel de l'appareil
    private var natY = 0
    private var lastRot = 0
    private var lastW = 0
    private var lastH = 0

    // Compte à rebours / fondu du volume
    private var lastTick = 0L
    private var fadeStartVolume = -1            // volume (%) au début du fondu, -1 = pas encore connu
    private var fadeDuration = 1.0
    private var lastSetVolume = -1
    private var lastSetAt = 0L
    private var originalVolume = -1               // volume (%) à rendre après l'arrêt de la diffusion
    private var link: CastLink? = null
    private var disc: CastDiscovery? = null
    private var wakeLock: PowerManager.WakeLock? = null    // le décompte continue écran éteint
    private var wifiLock: WifiManager.WifiLock? = null

    // Animation du +5
    private var pending = 0                      // ajouts de 5 min pas encore "arrivés" dans la bulle
    private val flyers = mutableListOf<View>()

    // Glissement de la bulle
    private var downX = 0f
    private var downY = 0f
    private var startCx = 0
    private var startCy = 0
    private var moved = false

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 250)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        cS = dp(56f)   // bulle : même taille repliée ou dépliée
        eS = dp(112f)  // dernier sous-bouton ; les autres grandissent entre cS et eS
        buildViews()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (!bubbleShown) showBubble()
        if (intent?.action == ACTION_START) startCountdown()
        if (intent?.action == ACTION_OPEN) openApp()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        running = false
        try { if (attached) wm.removeView(root) } catch (_: Exception) {}
        disc?.stop()
        link?.close()
        releaseLocks()
        instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- Notification

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("timer", "Minuterie", NotificationManager.IMPORTANCE_LOW)
        )
        // Un clic sur la notification passe par le service pour relever l'orientation actuelle
        val pi = PendingIntent.getService(
            this, 0,
            Intent(this, SleepTimerService::class.java).setAction(ACTION_OPEN),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "timer")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Bonne Nuit Cast")
            .setContentText("Minuterie de sommeil active (Chromecast)")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    // ---------------------------------------------------------------- Compte à rebours

    fun startCountdown() {
        if (running) return
        link?.close()
        link = CastLink(deviceHost, devicePort).also { it.start() }
        fadeStartVolume = -1                       // fixé dès que la Chromecast répond
        originalVolume = -1
        fadeDuration = max(1.0, remaining)
        lastSetVolume = -1
        lastSetAt = 0L
        lastTick = SystemClock.elapsedRealtime()
        running = true
        acquireLocks()
    }

    fun stopCountdown() {
        running = false
        lastSetVolume = -1
        releaseLocks()
    }

    /** Empêche le processeur et le Wi-Fi de s'endormir pendant le compte à rebours. */
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bonnenuitcast:minuterie")
                .apply { setReferenceCounted(false) }
        }
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bonnenuitcast:wifi")
            lock.setReferenceCounted(false)
            wifiLock = lock
        }
        wakeLock?.acquire()
        wifiLock?.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
    }

    /** Appelé quand la durée est modifiée pendant le compte à rebours. */
    fun onDurationChanged() {
        if (!running) return
        rebase()
    }

    private fun pct(level: Double): Int = (level * 100).roundToInt().coerceIn(0, 100)

    /** Le fondu repart du volume actuel de la Chromecast, sur le temps restant. */
    private fun rebase() {
        val l = link ?: return
        if (l.level < 0) { fadeStartVolume = -1; return }
        val cur = pct(l.level)
        fadeStartVolume = cur
        fadeDuration = max(1.0, remaining)
        lastSetVolume = cur
        lastSetAt = SystemClock.elapsedRealtime()
    }

    private fun tick() {
        checkScreenChange()
        val l = link
        if (l != null) {
            linkOk = l.connected
            linkFailures = l.failures
            volumePct = if (l.level >= 0) pct(l.level) else -1
            watchAddress(l)
        }
        if (running) {
            val now = SystemClock.elapsedRealtime()
            val elapsed = max(0.0, (now - lastTick) / 1000.0)
            lastTick = now
            remaining = max(0.0, remaining - elapsed)

            if (l != null && l.level >= 0) {
                val cur = pct(l.level)
                if (fadeStartVolume < 0) {
                    // Première réponse de la Chromecast : le fondu part de son volume actuel
                    fadeStartVolume = cur
                    originalVolume = cur
                    fadeDuration = max(1.0, remaining)
                    lastSetVolume = cur
                    lastSetAt = now
                } else if (l.lastStatusAt > lastSetAt + 1500 && abs(cur - lastSetVolume) > 4) {
                    // Volume modifié à la main (télécommande…) : le fondu repart du nouveau niveau
                    fadeStartVolume = cur
                    originalVolume = cur
                    fadeDuration = max(1.0, remaining)
                    lastSetVolume = cur
                    lastSetAt = now
                }
                if (fadeStartVolume >= 0) {
                    val fraction = if (fadeDuration > 0) max(0.0, remaining / fadeDuration) else 0.0
                    val next = ceil(fadeStartVolume * fraction).toInt().coerceIn(0, 100)
                    if (next != lastSetVolume) {
                        l.setVolume(next / 100.0)
                        lastSetVolume = next
                        lastSetAt = now
                    }
                }
            }

            if (remaining <= 0.0) finishCountdown()
        }
        updateTexts()
    }

    /** Si la Chromecast reste injoignable, on la recherche : son adresse a peut-être changé. */
    private fun watchAddress(l: CastLink) {
        if (l.connected) {
            disc?.stop(); disc = null
            return
        }
        if (l.failures >= 3 && disc == null && castId.isNotEmpty()) {
            disc = CastDiscovery(this) { list ->
                list.firstOrNull { it.id == castId }?.let { if (it.host != l.host) l.host = it.host }
            }.also { it.start() }
        }
    }

    @Suppress("DEPRECATION")
    private fun rotation(): Int = wm.defaultDisplay.rotation

    /** Point (x, y) de l'écran actuel -> même point du téléphone en position naturelle (portrait). */
    private fun toNatural(x: Int, y: Int, rot: Int, w: Int, h: Int): Pair<Int, Int> {
        val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        val wn = if (sideways) h else w
        val hn = if (sideways) w else h
        return when (rot) {
            Surface.ROTATION_90 -> Pair(wn - y, x)
            Surface.ROTATION_180 -> Pair(wn - x, hn - y)
            Surface.ROTATION_270 -> Pair(y, hn - x)
            else -> Pair(x, y)
        }
    }

    /** Point du téléphone en position naturelle -> coordonnées sur l'écran dans la rotation actuelle. */
    private fun toScreen(nx: Int, ny: Int, rot: Int, w: Int, h: Int): Pair<Int, Int> {
        val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        val wn = if (sideways) h else w
        val hn = if (sideways) w else h
        return when (rot) {
            Surface.ROTATION_90 -> Pair(ny, wn - nx)
            Surface.ROTATION_180 -> Pair(wn - nx, hn - ny)
            Surface.ROTATION_270 -> Pair(hn - ny, nx)
            else -> Pair(nx, ny)
        }
    }

    /** Mémorise l'endroit du téléphone où se trouve la bulle (indépendamment de l'orientation). */
    private fun rememberPosition() {
        val (w, h) = screen()
        val n = toNatural(cx, cy, lastRot, w, h)
        natX = n.first
        natY = n.second
    }

    /**
     * La bulle reste au même endroit physique du téléphone : si elle est dans un coin de l'écran
     * en portrait, elle reste dans ce même coin du téléphone quand on le tourne en paysage.
     */
    private fun checkScreenChange() {
        if (!bubbleShown) return
        val (w, h) = screen()
        val rot = rotation()
        if (lastW == 0 || lastH == 0) { lastW = w; lastH = h; lastRot = rot; return }
        if (w == lastW && h == lastH && rot == lastRot) return
        lastW = w
        lastH = h
        lastRot = rot
        val p = toScreen(natX, natY, rot, w, h)
        cx = p.first
        cy = p.second
        applyLayout()
    }

    private fun finishCountdown() {
        running = false
        lastSetVolume = -1
        val l = link
        l?.setVolume(0.0)                          // le volume descend à zéro
        val closeAfter: Long
        if (l == null || !l.connected) {
            toast("Chromecast injoignable à la fin du compte à rebours")
            closeAfter = 1500
        } else if (stopCast) {
            toast("Fin : arrêt de la diffusion")
            handler.postDelayed({ l.stopApp() }, 1200)
            handler.postDelayed({ l.requestStatus() }, 3500)
            // Une fois la diffusion arrêtée, on rend son volume d'avant à la Chromecast
            handler.postDelayed({
                if (!l.appRunning) {
                    if (originalVolume > 0) l.setVolume(originalVolume / 100.0)
                } else {
                    toast("La diffusion ne s'est pas arrêtée : volume laissé à zéro")
                }
            }, 5000)
            closeAfter = 6500
        } else {
            toast("Fin : volume à zéro, la diffusion continue.")
            closeAfter = 2000
        }
        // Ferme l'écran de l'appli, puis arrête le service (et donc la bulle)
        sendBroadcast(Intent(ACTION_FINISH).setPackage(packageName))
        handler.postDelayed({ stopSelf() }, closeAfter)
    }

    // ---------------------------------------------------------------- Sous-boutons

    private fun quit() {
        running = false
        toast("Bonne Nuit fermée")
        stopSelf()
    }

    private fun openApp() {
        // Rotation actuelle de l'écran (celle de la vidéo au premier plan) : l'appli s'ouvre dans la même
        @Suppress("DEPRECATION")
        val rotation = wm.defaultDisplay.rotation
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_ROTATION, rotation)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        if (expanded) toggleMenu()
    }

    private fun addFive() {
        remaining += 300
        if (running) rebase()
        animateAddFive()
    }

    /** Un "+5" part du bouton et plonge dans la bulle principale, qui grossit un instant. */
    private fun animateAddFive() {
        val from = subs[2]
        val flyer = TextView(this).apply {
            text = "+5"
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24f)
            setTypeface(typeface, Typeface.BOLD)
            background = circle(0xFFA84B58.toInt(), 0xFFE89AA2.toInt())
            translationX = from.translationX + (eS - cS) / 2f
            translationY = from.translationY + (eS - cS) / 2f
        }
        root.addView(flyer, FrameLayout.LayoutParams(cS, cS))
        flyers.add(flyer)
        pending++                                // le chiffre change seulement à l'arrivée
        flyer.animate()
            .translationX(bubble.translationX)
            .translationY(bubble.translationY)
            .scaleX(0.5f).scaleY(0.5f)
            .setDuration(600)
            .start()
        handler.postDelayed({
            root.removeView(flyer)
            flyers.remove(flyer)
            pending--
            updateTexts()
            bubble.animate().scaleX(1.4f).scaleY(1.4f).setDuration(150).withEndAction {
                bubble.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
            }.start()
        }, 620)
    }

    // ---------------------------------------------------------------- Bulle flottante

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun circle(fill: Int, stroke: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (stroke != null) setStroke(dp(1f), stroke)
    }

    private fun screen(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)    // taille réelle, suit la rotation de l'écran
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun subButton(label: CharSequence, font: Float, onClick: () -> Unit) = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, font)
        setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 2
        setPadding(0, 0, 0, 0)
        background = circle(0xFF4A2530.toInt(), 0xFFE89AA2.toInt())
        visibility = View.GONE
        setOnClickListener { onClick() }
    }

    /** Taille du sous-bouton i : progression régulière de la bulle (cS) jusqu'à eS. */
    private fun subSize(i: Int) = cS + (eS - cS) * (i + 1) / 3

    private fun buildViews() {
        root = FrameLayout(this)
        root.setOnClickListener { if (expanded) toggleMenu() }   // clic à l'extérieur : referme

        val plus = SpannableString("+5\nmin")
        plus.setSpan(RelativeSizeSpan(0.6f), 2, plus.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        subs = listOf(
            subButton("Quitter", 16f) { quit() },
            subButton("Menu", 21f) { openApp() },
            subButton(plus, 40f) { addFive() }
        )
        subs.forEachIndexed { i, v ->
            root.addView(v, FrameLayout.LayoutParams(subSize(i), subSize(i)))
        }

        bubble = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            background = circle(0xFF4A2530.toInt(), 0xFFE89AA2.toInt())   // comme les sous-boutons
            setOnTouchListener(bubbleTouch)
        }
        root.addView(bubble, FrameLayout.LayoutParams(cS, cS))

        lp = WindowManager.LayoutParams(
            cS, cS,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun showBubble() {
        val (w, h) = screen()
        cx = w - dp(24f) - cS / 2
        cy = h / 3
        lastW = w
        lastH = h
        lastRot = rotation()
        applyLayout()
        rememberPosition()
        bubbleShown = true
        updateTexts()
        handler.post(ticker)
        refreshBubbleVisibility()
    }

    /** La bulle n'existe qu'en dehors de l'appli : retirée quand l'écran Bonne Nuit est visible. */
    fun refreshBubbleVisibility() {
        if (!bubbleShown) return
        if (appInForeground) {
            if (expanded) { expanded = false; applyLayout() }
            if (attached) {
                try { wm.removeView(root) } catch (_: Exception) {}
                attached = false
            }
        } else if (!attached) {
            applyLayout()
            try {
                wm.addView(root, lp)
                attached = true
            } catch (e: Exception) {
                toast("Autorisation « affichage par-dessus les autres applis » manquante")
                stopSelf()
            }
        }
    }

    private val bubbleTouch = View.OnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                startCx = cx; startCy = cy
                moved = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!moved && abs(dx) + abs(dy) > dp(5f)) moved = true
                if (moved) {
                    cx = startCx + dx.toInt()
                    cy = startCy + dy.toInt()
                    applyLayout()          // recalcule aussi les sous-boutons en direct
                    rememberPosition()
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) toggleMenu()
                true
            }
            else -> true
        }
    }

    private fun toggleMenu() {
        expanded = !expanded
        applyLayout()
        updateTexts()
    }

    /** Place la bulle et, si le menu est ouvert, les sous-boutons. */
    private fun applyLayout() {
        val (w, h) = screen()
        val half = cS / 2
        cx = cx.coerceIn(half, w - half)
        cy = cy.coerceIn(half, h - half)

        (bubble.layoutParams as FrameLayout.LayoutParams).apply { width = cS; height = cS }
        bubble.requestLayout()
        updateAlpha()

        if (!expanded) {
            lp.width = cS; lp.height = cS
            lp.x = cx - half; lp.y = cy - half
            bubble.translationX = 0f; bubble.translationY = 0f
            subs.forEach { it.visibility = View.GONE }
            flyers.forEach { it.visibility = View.GONE }
        } else {
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.x = 0; lp.y = 0
            bubble.translationX = (cx - half).toFloat()
            bubble.translationY = (cy - half).toFloat()
            layoutSubs(w, h)
        }
        if (root.isAttachedToWindow) wm.updateViewLayout(root, lp)
    }

    /**
     * Sous-boutons alignés en ligne droite, toujours dans le même ordre en partant
     * de la bulle : Quitter, Menu, +5. La ligne part vers le centre de l'écran
     * si elle y tient en entier ; sinon on essaie l'horizontale / la verticale.
     */
    private fun layoutSubs(w: Int, h: Int) {
        val half = eS / 2.0
        // Distance du centre de la bulle au centre de chaque sous-bouton
        var edge = cS / 2.0
        val dist = subs.indices.map { i ->
            val d = edge + dp(6f) + subSize(i) / 2.0
            edge = d + subSize(i) / 2.0
            d
        }
        val full = dist.last()
        val base = atan2(h / 2.0 - cy, w / 2.0 - cx)
        val dirs = listOf(base, 0.0, PI / 2, PI, -PI / 2)
            .mapIndexed { i, a ->
                Pair(a, if (i == 0) -1.0 else abs(atan2(sin(a - base), cos(a - base))))
            }
            .sortedBy { it.second }

        fun room(pos: Double, u: Double, size: Int): Double =
            if (abs(u) < 1e-6) Double.MAX_VALUE
            else if (u > 0) (size - half - pos) / u
            else (pos - half) / -u

        var bestS = -1.0                              // 1.0 = espacement complet
        var bux = 0.0
        var buy = 0.0
        for ((a, _) in dirs) {
            val ux = cos(a)
            val uy = sin(a)
            val maxD = min(room(cx.toDouble(), ux, w), room(cy.toDouble(), uy, h))
            val s = min(1.0, maxD / full)
            if (s > bestS + 1e-6) { bestS = s; bux = ux; buy = uy }
            if (s >= 1.0) break
        }
        subs.forEachIndexed { i, v ->
            v.visibility = View.VISIBLE
            val size = subSize(i)
            val d = dist[i] * bestS
            // On garde chaque sous-bouton entier à l'écran
            v.translationX = (cx + bux * d - size / 2.0).toFloat().coerceIn(0f, (w - size).toFloat())
            v.translationY = (cy + buy * d - size / 2.0).toFloat().coerceIn(0f, (h - size).toFloat())
        }
    }

    private fun updateTexts() {
        val m = mins(remaining - pending * 300)
        val s = SpannableString("$m\nmin")
        s.setSpan(
            RelativeSizeSpan(0.6f), m.toString().length, s.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        bubble.text = s
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
        updateAlpha()
    }

    /** Bulle un peu transparente quand elle est repliée, opaque quand le menu est ouvert. */
    private fun updateAlpha() {
        bubble.alpha = if (expanded) 1f else 0.55f
    }
}
