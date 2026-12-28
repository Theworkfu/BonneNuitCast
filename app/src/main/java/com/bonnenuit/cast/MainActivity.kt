package com.bonnenuit.cast

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.Spinner
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max

/** Écran principal « Bonne Nuit Cast » : durée, Chromecast à baisser, démarrer / arrêter, arrêt de la diffusion. */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var scroll: LockableScrollView
    private lateinit var moonTv: TextView
    private lateinit var titleTv: TextView
    private lateinit var timerTv: TextView
    private lateinit var stateTv: TextView
    private lateinit var card: LinearLayout
    private lateinit var rangeRow: LinearLayout
    private lateinit var durLabel: TextView
    private lateinit var seek: SeekBar
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var pauseCb: CheckBox
    private lateinit var devRow: LinearLayout
    private lateinit var devLabel: TextView
    private lateinit var devBox: LinearLayout
    private lateinit var devSpinner: Spinner
    private lateinit var discovery: CastDiscovery
    private val discovered = ArrayList<CastDev>()
    private var shownDevs: List<CastDev> = emptyList()
    private var shownItems: List<String> = emptyList()
    private var selDev: CastDev? = null
    private var devUpdating = false
    private lateinit var appRow: LinearLayout
    private lateinit var appLabel: TextView
    private lateinit var appBox: LinearLayout
    private lateinit var appSpinner: Spinner
    private val prefs by lazy { getSharedPreferences("bonnenuit", MODE_PRIVATE) }
    private var chosenPkg = ""
    private var shownPkgs: List<String> = emptyList()
    private var spinnerUpdating = false
    private var launching = false
    private var overlay: FrameLayout? = null
    private var stepOverlay: Runnable? = null
    private var stepLaunch: Runnable? = null
    private lateinit var blink: ObjectAnimator
    private var touching = false
    private var orientationListener: OrientationEventListener? = null

    // Fermeture de l'appli à la fin du compte à rebours
    private val finishReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            finishAndRemoveTask()
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 250)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(s: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun LinearLayout.addTo(v: View, topDp: Int = 0) {
        addView(v, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = 0xFF0A1018.toInt()
        val muted = 0xFFA9BACB.toInt()
        val cyan = 0xFF59C9EE.toInt()
        window.statusBarColor = bg

        scroll = LockableScrollView(this).apply {
            setBackgroundColor(bg)
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        moonTv = label("🌙", 40f, Color.WHITE).apply { gravity = Gravity.CENTER }
        titleTv = label("BONNE NUIT", 20f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
        }
        timerTv = label("25:00", 42f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        stateTv = label("", 13f, muted).apply { gravity = Gravity.CENTER }

        // Carte « durée restante »
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF17283A.toInt(), 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(label("Durée restante", 15f, Color.WHITE, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        durLabel = label("25 min", 15f, Color.WHITE, true)
        row.addView(durLabel)
        card.addTo(row)

        seek = SeekBar(this).apply {
            max = 119                                   // 1 à 120 min
            progressTintList = ColorStateList.valueOf(cyan)
            thumbTintList = ColorStateList.valueOf(cyan)
        }
        card.addTo(seek, 8)
        rangeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rangeRow.addView(label("1 min", 13f, muted),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        rangeRow.addView(label("120 min", 13f, muted))
        card.addTo(rangeRow)

        startBtn = Button(this).apply {
            text = "DÉMARRER"
            setTextColor(Color.WHITE)
            background = rounded(0xFF176B3A.toInt(), 12)
        }
        stopBtn = Button(this).apply {
            text = "ARRÊTER"
            setTextColor(Color.WHITE)
            background = rounded(0xFF3D454E.toInt(), 12)
        }
        pauseCb = CheckBox(this).apply {
            text = "Arrêter la diffusion à la fin"
            textSize = 14f
            setTextColor(0xFFD9E4EE.toInt())
            SleepTimerService.stopCast = prefs.getBoolean("stopCast", true)
            isChecked = SleepTimerService.stopCast
            setOnCheckedChangeListener { _, c ->
                SleepTimerService.stopCast = c
                prefs.edit().putBoolean("stopCast", c).apply()
            }
        }

        // Menu « Chromecast » : les appareils Cast trouvés sur le Wi-Fi
        devLabel = label("Chromecast à baisser", 13f, muted)
        devSpinner = Spinner(this).apply {
            setPopupBackgroundDrawable(rounded(0xFF17283A.toInt(), 10))
            background?.setColorFilter(muted, PorterDuff.Mode.SRC_ATOP)
        }
        devBox = LinearLayout(this).apply {
            background = rounded(0xFF17283A.toInt(), 10)
            setPadding(dp(8), 0, dp(4), 0)
            gravity = Gravity.CENTER_VERTICAL
            addView(devSpinner, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        devRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(devLabel)
            addView(devBox, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) })
        }
        selDev = loadDev()
        refreshDevSpinner()
        devSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (devUpdating) return
                shownDevs.getOrNull(pos)?.let { d ->
                    if (d.id != selDev?.id) { selDev = d; saveDev(d) }
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        discovery = CastDiscovery(this) { list ->
            discovered.clear()
            discovered.addAll(list)
            // Même Chromecast mais adresse changée : on met à jour
            selDev?.let { s ->
                list.firstOrNull { it.id == s.id }?.let { f -> if (f != s) { selDev = f; saveDev(f) } }
            }
            refreshDevSpinner()
        }

        // Menu « Ouvrir après Démarrer » (juste au-dessus de la case de pause)
        appLabel = label("Ouvrir après Démarrer", 13f, muted)
        appSpinner = Spinner(this).apply {
            setPopupBackgroundDrawable(rounded(0xFF17283A.toInt(), 10))
            background?.setColorFilter(muted, PorterDuff.Mode.SRC_ATOP)
        }
        appBox = LinearLayout(this).apply {
            background = rounded(0xFF17283A.toInt(), 10)
            setPadding(dp(8), 0, dp(4), 0)
            gravity = Gravity.CENTER_VERTICAL
            addView(appSpinner, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        appRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appLabel)
            addView(appBox, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) })
        }
        chosenPkg = prefs.getString("chosenApp", "") ?: ""
        refreshAppSpinner()
        appSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (spinnerUpdating) return
                when (pos) {
                    0 -> saveChosen("")
                    1 -> openBrowse()
                    else -> shownPkgs.getOrNull(pos - 2)?.let { pkg ->
                        // Déjà en haut et déjà choisie : rien à changer
                        if (pos == 2 && pkg == chosenPkg) return
                        // L'appli choisie remonte en haut de la liste (la plus récente d'abord)
                        addRecent(pkg)
                        saveChosen(pkg)
                        appSpinner.post { refreshAppSpinner() }
                    }
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        // Au (re)démarrage, on reprend la dernière durée réglée (sauf si un compte à rebours est en cours)
        if (SleepTimerService.instance == null) {
            val last = getSharedPreferences("bonnenuit", MODE_PRIVATE).getInt("lastMinutes", 25)
            SleepTimerService.remaining = last * 60.0
        }

        setContentView(scroll)
        assemble()

        blink = ObjectAnimator.ofFloat(timerTv, "alpha", 1f, 0.15f).apply {
            duration = 500
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    SleepTimerService.remaining = (p + 1) * 60.0
                    SleepTimerService.instance?.onDurationChanged()
                    render()
                }
            }
            override fun onStartTrackingTouch(s: SeekBar?) { touching = true }
            override fun onStopTrackingTouch(s: SeekBar?) {
                touching = false
                // On mémorise le dernier réglage pour le prochain lancement de l'appli
                getSharedPreferences("bonnenuit", MODE_PRIVATE)
                    .edit().putInt("lastMinutes", (s?.progress ?: 24) + 1).apply()
            }
        })

        startBtn.setOnClickListener { startTimer() }
        stopBtn.setOnClickListener { SleepTimerService.instance?.stopCountdown(); render() }

        val filter = IntentFilter(SleepTimerService.ACTION_FINISH)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(finishReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(finishReceiver, filter)
        }

        if (savedInstanceState == null) applyLaunchOrientation(intent)
    }

    /**
     * Portrait : une seule colonne. Paysage : deux colonnes (titre + minuterie à gauche,
     * réglages et boutons à droite) pour tout voir sans défiler.
     */
    private fun assemble() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        listOf(moonTv, titleTv, timerTv, stateTv, card, devRow, startBtn, stopBtn, appRow, pauseCb)
            .forEach { (it.parent as? ViewGroup)?.removeView(it) }

        // Même colonne en portrait et en paysage ; en paysage tout est un peu plus compact
        moonTv.textSize = if (land) 20f else 40f
        titleTv.textSize = if (land) 18f else 20f
        timerTv.textSize = if (land) 30f else 42f
        stateTv.textSize = if (land) 12f else 13f
        rangeRow.visibility = if (land) View.GONE else View.VISIBLE     // « 1 min / 120 min » masqué en paysage
        devLabel.visibility = if (land) View.GONE else View.VISIBLE
        (devBox.layoutParams as LinearLayout.LayoutParams).apply {
            height = dp(if (land) 34 else 44)
            topMargin = dp(if (land) 0 else 4)
        }
        appLabel.visibility = if (land) View.GONE else View.VISIBLE
        (appBox.layoutParams as LinearLayout.LayoutParams).apply {
            height = dp(if (land) 34 else 44)
            topMargin = dp(if (land) 0 else 4)
        }
        val cbH = dp(if (land) 32 else 48)
        pauseCb.minHeight = cbH
        pauseCb.minimumHeight = cbH
        pauseCb.textSize = if (land) 13f else 14f
        val btnH = dp(if (land) 36 else 48)
        listOf(startBtn, stopBtn).forEach { it.minHeight = btnH; it.minimumHeight = btnH }
        val cp = dp(if (land) 8 else 14)
        card.setPadding(dp(14), cp, dp(14), cp)

        // Paysage : on enlève les marges internes de police (c'est ce qui créait le grand vide
        // entre la lune et le compte à rebours)
        listOf(moonTv, titleTv, timerTv, stateTv).forEach { it.includeFontPadding = !land }

        val vPad = dp(if (land) 4 else 32)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), vPad, dp(24), vPad)
            if (land) gravity = Gravity.CENTER_VERTICAL
        }
        if (land) {
            // Hauteurs fixes : l'emoji lune et les chiffres ont des lignes de texte bien plus
            // hautes que leur dessin (selon la police du téléphone), d'où le grand vide.
            // Ici la place réservée est celle du dessin ; le texte est centré dedans.
            col.clipChildren = false
            val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
            val moonBox = FrameLayout(this).apply {
                clipChildren = false
                addView(moonTv, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
            }
            head.addView(moonBox, LinearLayout.LayoutParams(wrap, dp(22)))
            head.addView(titleTv, LinearLayout.LayoutParams(wrap, wrap)
                .apply { marginStart = dp(10) })
            col.addTo(head)
            val timerBox = FrameLayout(this).apply {
                clipChildren = false
                addView(timerTv, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, wrap, Gravity.CENTER_VERTICAL))
            }
            col.addView(timerBox, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))
            col.addTo(stateTv, 0)
            col.addTo(card, 6)
            col.addTo(devRow, 6)
            col.addTo(startBtn, 8)
            col.addTo(stopBtn, 6)
            col.addTo(appRow, 6)
            col.addTo(pauseCb, 2)
        } else {
            col.addTo(moonTv)
            col.addTo(titleTv, 8)
            col.addTo(timerTv, 16)
            col.addTo(stateTv, 2)
            col.addTo(card, 22)
            col.addTo(devRow, 16)
            col.addTo(startBtn, 12)
            col.addTo(stopBtn, 10)
            col.addTo(appRow, 16)
            col.addTo(pauseCb, 8)
        }
        scroll.locked = false
        scroll.scrollTo(0, 0)
        scroll.removeAllViews()
        scroll.addView(col, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Paysage : aucun défilement possible ; si malgré tout le contenu dépasse
        // (petit écran, grande police), on le réduit pour que tout tienne d'un coup.
        scroll.locked = land
        if (land) {
            col.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
                val h = bottom - top
                val avail = scroll.height
                if (avail > 0 && h > avail) {
                    val f = avail.toFloat() / h
                    v.pivotX = v.width / 2f
                    v.pivotY = 0f
                    v.scaleX = f
                    v.scaleY = f
                } else {
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
            }
        }
    }

    /** ScrollView qu'on peut verrouiller (paysage : tout doit rentrer sans défiler). */
    class LockableScrollView(ctx: Context) : ScrollView(ctx) {
        var locked = false
        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
            if (locked) false else super.onInterceptTouchEvent(ev)
        override fun onTouchEvent(ev: MotionEvent): Boolean =
            if (locked) false else super.onTouchEvent(ev)
        override fun scrollTo(x: Int, y: Int) {
            if (!locked) super.scrollTo(x, y)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        assemble()
    }

    private fun startTimer() {
        val dev = selDev
        if (dev == null) {
            Toast.makeText(
                this,
                "Choisis d'abord une Chromecast (même Wi-Fi que le téléphone).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        SleepTimerService.deviceHost = dev.host
        SleepTimerService.devicePort = dev.port
        SleepTimerService.deviceName = dev.name
        SleepTimerService.castId = dev.id
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Autorise l'affichage par-dessus les autres applis, puis reviens appuyer sur Démarrer.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"))
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (SleepTimerService.remaining <= 0.0) {
            SleepTimerService.remaining = (seek.progress + 1) * 60.0
        }
        startForegroundService(
            Intent(this, SleepTimerService::class.java).setAction(SleepTimerService.ACTION_START)
        )
        launchChosenApp()
    }

    // ───────────── Choix de la Chromecast ─────────────

    private fun loadDev(): CastDev? {
        val id = prefs.getString("devId", "") ?: ""
        if (id.isEmpty()) return null
        return CastDev(
            prefs.getString("devName", "Chromecast") ?: "Chromecast",
            prefs.getString("devHost", "") ?: "",
            prefs.getInt("devPort", 8009),
            id
        )
    }

    private fun saveDev(d: CastDev) {
        prefs.edit().putString("devId", d.id).putString("devName", d.name)
            .putString("devHost", d.host).putInt("devPort", d.port).apply()
    }

    private fun devAdapter(items: List<String>) =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(p: Int, v: View?, parent: ViewGroup): View =
                (super.getView(p, v, parent) as TextView).apply {
                    setTextColor(Color.WHITE); textSize = 14f; maxLines = 1
                }
            override fun getDropDownView(p: Int, v: View?, parent: ViewGroup): View =
                (super.getDropDownView(p, v, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    setBackgroundColor(0xFF17283A.toInt())
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                }
        }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    /** Liste : les Chromecast trouvées, plus celle déjà choisie (même si pas encore retrouvée). */
    private fun refreshDevSpinner() {
        val list = ArrayList<CastDev>(discovered)
        selDev?.let { s -> if (list.none { it.id == s.id }) list.add(0, s) }
        if (selDev == null && list.isNotEmpty()) {
            selDev = list[0]
            saveDev(list[0])
        }
        shownDevs = list
        val items = if (list.isEmpty()) listOf("Recherche de Chromecast…") else list.map { it.name }
        devUpdating = true
        if (items != shownItems) {
            devSpinner.adapter = devAdapter(items)
            shownItems = items
        }
        val idx = list.indexOfFirst { it.id == selDev?.id }
        devSpinner.setSelection(if (idx >= 0) idx else 0, false)
        devUpdating = false
    }

    // ───────────── Choix de l'appli à lancer après Démarrer ─────────────

    private fun loadRecents(): List<String> =
        (prefs.getString("recentApps", "") ?: "").split(",").filter { it.isNotBlank() }

    private fun appLabelOf(pkg: String): String = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
    } catch (_: Exception) { pkg }

    private fun saveChosen(pkg: String) {
        chosenPkg = pkg
        prefs.edit().putString("chosenApp", pkg).apply()
    }

    private fun addRecent(pkg: String) {
        val l = (listOf(pkg) + loadRecents().filter { it != pkg }).take(5)
        prefs.edit().putString("recentApps", l.joinToString(",")).apply()
    }

    /** Menu : une icône à gauche de chaque ligne (celle de l'appli, pour les applis). */
    private fun spinnerAdapter(items: List<String>, icons: List<Drawable?>) =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            private fun row(p: Int, dropdown: Boolean): View {
                val size = dp(if (dropdown) 32 else 26)
                val r = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (dropdown) {
                        setBackgroundColor(0xFF17283A.toInt())
                        setPadding(dp(16), dp(10), dp(16), dp(10))
                    } else {
                        setPadding(dp(4), 0, 0, 0)
                    }
                }
                r.addView(ImageView(context).apply { setImageDrawable(icons[p]) },
                    LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) })
                r.addView(TextView(context).apply {
                    text = items[p]
                    textSize = if (dropdown) 15f else 14f
                    maxLines = 1
                    setTextColor(if (dropdown && p == 1) 0xFF59C9EE.toInt() else Color.WHITE)
                })
                return r
            }
            override fun getView(p: Int, v: View?, parent: ViewGroup): View = row(p, false)
            override fun getDropDownView(p: Int, v: View?, parent: ViewGroup): View = row(p, true)
        }

    private fun menuIcon(res: Int, color: Int): Drawable? =
        getDrawable(res)?.mutate()?.apply { setColorFilter(color, PorterDuff.Mode.SRC_ATOP) }

    /** Reconstruit la liste : Aucune, Parcourir…, puis les 5 dernières applis choisies. */
    private fun refreshAppSpinner() {
        val pm = packageManager
        shownPkgs = loadRecents().filter { pm.getLaunchIntentForPackage(it) != null }
        val items = listOf("Aucune", "Parcourir…") + shownPkgs.map { appLabelOf(it) }
        spinnerUpdating = true
        val icons = listOf(
            menuIcon(android.R.drawable.ic_menu_close_clear_cancel, 0xFFA9BACB.toInt()),
            menuIcon(android.R.drawable.ic_menu_search, 0xFF59C9EE.toInt())
        ) + shownPkgs.map { try { pm.getApplicationIcon(it) } catch (_: Exception) { null } }
        appSpinner.adapter = spinnerAdapter(items, icons)
        val idx = shownPkgs.indexOf(chosenPkg)
        appSpinner.setSelection(if (idx >= 0) idx + 2 else 0, false)
        if (idx < 0 && chosenPkg.isNotEmpty()) saveChosen("")
        spinnerUpdating = false
    }

    private class AppEntry(val label: String, val pkg: String, val info: ResolveInfo)

    /** « Parcourir… » : liste de toutes les applis du téléphone, avec recherche. */
    private fun openBrowse() {
        val pm = packageManager
        val entries = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it) }
            .sortedBy { it.label.lowercase() }
        var shown = entries

        val list = ListView(this)
        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(i: Int) = shown[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, parent: ViewGroup): View {
                val row = (v as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    addView(ImageView(context), LinearLayout.LayoutParams(dp(40), dp(40)))
                    addView(TextView(context).apply {
                        textSize = 15f; setTextColor(Color.WHITE); maxLines = 1
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(14) })
                }
                val e = shown[i]
                (row.getChildAt(0) as ImageView).setImageDrawable(e.info.loadIcon(pm))
                (row.getChildAt(1) as TextView).text = e.label
                return row
            }
        }
        list.adapter = adapter

        val search = EditText(this).apply {
            hint = "Rechercher une appli"
            setHintTextColor(0xFFA9BACB.toInt())
            setTextColor(Color.WHITE)
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) {
                    val q = e?.toString()?.trim().orEmpty()
                    shown = if (q.isEmpty()) entries else entries.filter { it.label.contains(q, true) }
                    adapter.notifyDataSetChanged()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(search)
            val h = minOf(dp(380), (resources.displayMetrics.heightPixels * 0.55).toInt())
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Choisir une appli")
            .setView(box)
            .setNegativeButton("Annuler", null)
            .create()
        list.setOnItemClickListener { _, _, pos, _ ->
            val pkg = shown[pos].pkg
            addRecent(pkg)
            saveChosen(pkg)
            dialog.dismiss()
        }
        // Dans tous les cas (choix ou annulation), le menu reprend l'état réel
        dialog.setOnDismissListener { refreshAppSpinner() }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
    }

    // ───────────── Animation de passage vers l'appli choisie ─────────────

    /**
     * Après Démarrer : le bouton s'enfonce, l'écran s'estompe, l'icône de l'appli apparaît,
     * puis l'appli s'ouvre en glissant depuis le bas. Le compte à rebours continue (bulle).
     */
    private fun launchChosenApp() {
        if (chosenPkg.isEmpty() || launching) return
        val pm = packageManager
        val li = pm.getLaunchIntentForPackage(chosenPkg)
        if (li == null) {
            Toast.makeText(this, "Appli introuvable, choisis-en une autre.", Toast.LENGTH_LONG).show()
            return
        }
        launching = true
        // La bulle flottante apparaît dès le début de l'animation (et plus seulement après)
        SleepTimerService.appInForeground = false
        SleepTimerService.instance?.refreshBubbleVisibility()
        val name = appLabelOf(chosenPkg)
        val icon = try { pm.getApplicationIcon(chosenPkg) } catch (_: Exception) { null }

        // 1) appui : bouton enfoncé, lune qui s'agrandit
        startBtn.animate().scaleX(0.94f).scaleY(0.94f).setDuration(300).start()
        moonTv.animate().scaleX(1.18f).scaleY(1.18f).rotation(-8f).setDuration(700).start()

        // 2) l'écran s'estompe, l'icône apparaît avec un léger rebond
        stepOverlay = Runnable {
            scroll.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(1000).start()
            val ov = FrameLayout(this).apply {
                setBackgroundColor(0xFF0A1018.toInt())
                alpha = 0f
                isClickable = true
            }
            val center = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val iv = ImageView(this).apply {
                setImageDrawable(icon)
                scaleX = 0.4f; scaleY = 0.4f; alpha = 0f
            }
            center.addView(iv, LinearLayout.LayoutParams(dp(76), dp(76)))
            val tv = label("Ouverture de $name…", 14f, 0xFFA9BACB.toInt()).apply {
                gravity = Gravity.CENTER
                alpha = 0f
                translationY = dp(6).toFloat()
            }
            center.addView(tv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) })
            ov.addView(center, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addContentView(ov, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            overlay = ov
            ov.animate().alpha(1f).setDuration(800).start()
            iv.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(200).setDuration(1200)
                .setInterpolator(OvershootInterpolator()).start()
            tv.animate().alpha(1f).translationY(0f).setStartDelay(900).setDuration(900).start()
        }
        handler.postDelayed(stepOverlay!!, 700)

        // 3) ouverture de l'appli : elle glisse depuis le bas
        stepLaunch = Runnable {
            startActivity(li)
            if (Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.slide_up_in, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(R.anim.slide_up_in, 0)
            }
        }
        handler.postDelayed(stepLaunch!!, 3000)
    }

    /** Remet l'écran dans son état normal (retour dans Bonne Nuit). */
    private fun resetTransition() {
        stepOverlay?.let { handler.removeCallbacks(it) }
        stepLaunch?.let { handler.removeCallbacks(it) }
        stepOverlay = null; stepLaunch = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
        scroll.animate().cancel()
        scroll.alpha = 1f; scroll.scaleX = 1f; scroll.scaleY = 1f
        startBtn.animate().cancel(); startBtn.scaleX = 1f; startBtn.scaleY = 1f
        moonTv.animate().cancel(); moonTv.scaleX = 1f; moonTv.scaleY = 1f; moonTv.rotation = 0f
        launching = false
    }

    private fun fmt(s: Double): String {
        val t = max(0.0, s).toInt()
        return "%02d:%02d".format(t / 60, t % 60)
    }

    private fun render() {
        val running = SleepTimerService.running
        val rem = SleepTimerService.remaining
        timerTv.text = fmt(rem)
        stateTv.text = when {
            running && !SleepTimerService.linkOk ->
                if (SleepTimerService.linkFailures >= 2) "Chromecast injoignable… même Wi-Fi ?"
                else "Connexion à ${SleepTimerService.deviceName}…"
            running -> {
                val v = SleepTimerService.volumePct
                if (v >= 0) "Baisse du volume de ${SleepTimerService.deviceName} ($v %)"
                else "Baisse progressive du volume"
            }
            rem <= 0.0 -> "Compte à rebours terminé"
            else -> "Compte à rebours arrêté"
        }
        val m = SleepTimerService.mins(rem)
        durLabel.text = "$m min"
        if (!touching) seek.progress = m.coerceIn(1, 120) - 1

        startBtn.isEnabled = !running
        stopBtn.isEnabled = running
        startBtn.alpha = if (running) 0.35f else 1f
        stopBtn.alpha = if (running) 1f else 0.35f

        // Le compte à rebours clignote quand il n'est pas actif
        if (!running) {
            if (!blink.isRunning) blink.start()
        } else {
            if (blink.isRunning) blink.cancel()
            timerTv.alpha = 1f
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLaunchOrientation(intent)
    }

    /**
     * Ouverte depuis la bulle (ou la notification) : l'appli prend l'orientation de l'écran
     * à ce moment-là (ex. une vidéo en paysage). Dès que le téléphone est physiquement tenu
     * dans cette orientation, on rend la main au capteur pour suivre les rotations suivantes.
     */
    private fun applyLaunchOrientation(i: Intent?) {
        val rot = i?.getIntExtra(SleepTimerService.EXTRA_ROTATION, -1) ?: -1
        if (rot < 0) return
        orientationListener?.disable()
        orientationListener = null

        val landscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        if (!landscape) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            return
        }
        requestedOrientation = if (rot == Surface.ROTATION_90)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE

        val l = object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) return
                if ((deg in 60..120) || (deg in 240..300)) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    disable()
                }
            }
        }
        orientationListener = l
        if (l.canDetectOrientation()) l.enable()
    }

    override fun onResume() {
        super.onResume()
        resetTransition()
        discovery.start()
        SleepTimerService.appInForeground = true          // la bulle disparaît dans l'appli
        SleepTimerService.instance?.refreshBubbleVisibility()
        handler.post(poller)
    }

    override fun onPause() {
        handler.removeCallbacks(poller)
        discovery.stop()
        blink.cancel()
        timerTv.alpha = 1f
        SleepTimerService.appInForeground = false         // la bulle revient en dehors
        SleepTimerService.instance?.refreshBubbleVisibility()
        super.onPause()
    }

    override fun onDestroy() {
        orientationListener?.disable()
        try { unregisterReceiver(finishReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}
