package com.example.cabletest

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/** Conteneur horizontal : on retient où le doigt a commencé pour caler la page au relâchement. */
private class Pager(ctx: Context) : HorizontalScrollView(ctx) {
    private var downX = 0
    var onRelease: ((Int) -> Unit)? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) downX = scrollX
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            val from = downX
            post { onRelease?.invoke(from) }
        }
        return handled
    }
}

class MainActivity : Activity() {

    private val owner = "ButMed" // ton nom affiché dans l'appli
    private val blue = Color.parseColor("#1976D2")
    private val channelId = "alerte_batterie"

    private lateinit var root: LinearLayout
    private lateinit var banner: TextView
    private lateinit var pageTitle: TextView
    private lateinit var dots: LinearLayout
    private lateinit var pager: Pager
    private lateinit var powerText: TextView
    private lateinit var batteryText: TextView
    private lateinit var dataStatus: TextView
    private lateinit var speedText: TextView
    private lateinit var pickBtn: Button
    private lateinit var sizeBtn: Button
    private lateinit var alertBtn: Button
    private lateinit var thresholdBtn: Button

    private val dotViews = ArrayList<View>()
    private val pageNames = arrayOf("Charge", "Batterie", "Données", "Réglages")
    private var pageW = 0
    private var shownPage = -1

    private val handler = Handler(Looper.getMainLooper())
    private var maxWatts = 0.0
    private var diskName: String? = null
    private var lastSpeed = ""
    private var busy = false
    private var pollCount = 0
    private val log = ArrayList<String>()

    private val reqTree = 42
    private val reqExport = 43
    private val sizes = intArrayOf(128, 256, 512, 1024)
    private var sizeIdx = 1

    private val thresholds = intArrayOf(70, 80, 85, 90, 95, 100)
    private var alerted = false

    private val prefs by lazy { getSharedPreferences("cabletest", Context.MODE_PRIVATE) }
    private var alertOn: Boolean
        get() = prefs.getBoolean("alert_on", true)
        set(v) { prefs.edit().putBoolean("alert_on", v).apply() }
    private var threshold: Int
        get() = prefs.getInt("threshold", 90)
        set(v) { prefs.edit().putInt("threshold", v).apply() }

    private val sdRegex = Regex("(?i)(\\bSD\\b|micro\\s?SD|carte|memory card)")

    // ---------- Outils d'interface ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun mw() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun roundBg(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun tv(size: Float, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(Color.parseColor("#212121"))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun blueButton(label: String, compact: Boolean = false, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = if (compact) 14f else 16f
            setTextColor(Color.WHITE)
            background = roundBg(blue)
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            } else {
                mw().apply { topMargin = dp(10) }
            }
            setOnClickListener { onClick() }
        }

    private fun setBackdrop(color: Int) {
        root.setBackgroundColor(color)
        window.statusBarColor = color
    }

    private fun updateDots(idx: Int) {
        shownPage = idx
        pageTitle.text = pageNames[idx]
        dotViews.forEachIndexed { k, v ->
            v.background = roundBg(if (k == idx) blue else Color.parseColor("#BDBDBD"))
        }
    }

    private fun goToPage(p: Int) {
        val t = p.coerceIn(0, pageNames.size - 1)
        pager.smoothScrollTo(t * pageW, 0)
        updateDots(t)
    }

    private fun snapFrom(startX: Int) {
        val base = (startX + pageW / 2) / pageW
        val d = pager.scrollX - startX
        var p = base
        if (d > pageW / 6) p++ else if (d < -pageW / 6) p--
        goToPage(p)
    }

    // ---------- Création de l'écran ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pageW = resources.displayMetrics.widthPixels
        val pad = dp(16)

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // En-tête fixe : titre, bouton Quitter, bandeau d'état, pastilles de page
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(28), pad, 0)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(tv(22f, true).apply { text = "Test câble USB-C" })
        titles.addView(tv(13f).apply { text = "par $owner" })
        top.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(blueButton("Quitter", true) { finishAffinity() })
        header.addView(top, mw())

        banner = tv(20f, true).apply {
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        header.addView(banner, mw().apply { topMargin = dp(10) })

        dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        pageNames.forEach { _ ->
            val v = View(this)
            dots.addView(v, LinearLayout.LayoutParams(dp(36), dp(6)).apply {
                setMargins(dp(4), 0, dp(4), 0)
            })
            dotViews.add(v)
        }
        header.addView(dots, mw().apply { topMargin = dp(12) })

        pageTitle = tv(18f, true).apply { gravity = Gravity.CENTER }
        header.addView(pageTitle, mw())
        root.addView(header, mw())

        // Pages
        fun page(content: LinearLayout.() -> Unit): ScrollView {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, dp(4), pad, pad)
                content()
            }
            return ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(col)
            }
        }

        val p1 = page {
            powerText = tv(16f)
            addView(powerText)
            addView(tv(12f).apply {
                setTextColor(Color.parseColor("#616161"))
                text = "Puissance mesurée côté batterie : le chargeur fournit un peu plus. " +
                    "Pour un test fiable : batterie sous 50 %, écran éteint. " +
                    "Compare plusieurs câbles avec le même chargeur."
            })
            addView(blueButton("Remettre le maximum à zéro") { maxWatts = 0.0 })
        }

        val p2 = page {
            batteryText = tv(16f)
            addView(batteryText)
        }

        val p3 = page {
            dataStatus = tv(16f).apply { setPadding(pad, pad, pad, pad) }
            addView(dataStatus, mw())
            sizeBtn = blueButton("") { cycleSize() }
            addView(sizeBtn)
            pickBtn = blueButton("Choisir le disque et lancer le test") { pickFolder() }
            addView(pickBtn)
            speedText = tv(16f)
            addView(speedText)
        }

        val p4 = page {
            alertBtn = blueButton("") { alertOn = !alertOn; updateSettingsText() }
            addView(alertBtn)
            thresholdBtn = blueButton("") { cycleThreshold() }
            addView(thresholdBtn)
            addView(blueButton("Tester l'alerte (son + notification)") { fireAlert(threshold) })
            addView(blueButton("Exporter en fichier (Drive, Téléchargements…)") { exportCsv() })
            addView(blueButton("Partager les résultats") { shareResults() })
            addView(tv(12f).apply {
                setTextColor(Color.parseColor("#616161"))
                text = "L'alerte se déclenche quand la batterie atteint le seuil pendant la charge. " +
                    "Elle fonctionne tant que l'appli est ouverte ou en arrière-plan : ne la ferme pas " +
                    "depuis les applications récentes.\n\nApplication créée par $owner"
            }, mw().apply { topMargin = dp(16) })
        }

        val pagesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(p1, p2, p3, p4).forEach {
            pagesRow.addView(it, LinearLayout.LayoutParams(pageW, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        pager = Pager(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(
                pagesRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            onRelease = { from -> snapFrom(from) }
            setOnScrollChangeListener { _, x, _, _, _ ->
                val idx = ((x + pageW / 2) / pageW).coerceIn(0, pageNames.size - 1)
                if (idx != shownPage) updateDots(idx)
            }
        }
        root.addView(pager, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        updateDots(0)
        updateSizeText()
        updateSettingsText()

        // Autorisation des notifications (Android 13+)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }

        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        handler.post(poll)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
    }

    private val poll = object : Runnable {
        override fun run() {
            updateBatteryUi()
            updateUsb()
            handler.postDelayed(this, 1000)
        }
    }

    // ---------- Alerte batterie ----------

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            if (level >= 0 && scale > 0) checkAlert(level * 100 / scale, plugged)
        }
    }

    private fun checkAlert(pct: Int, plugged: Int) {
        if (plugged == 0 || pct < threshold) {
            alerted = false
            return
        }
        if (alertOn && !alerted) {
            alerted = true
            fireAlert(pct)
        }
    }

    @Suppress("DEPRECATION")
    private fun fireAlert(pct: Int) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(this, uri)?.play()
        } catch (_: Exception) {}
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val builder: Notification.Builder
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(channelId, "Alerte batterie", NotificationManager.IMPORTANCE_HIGH)
                ch.setSound(null, null) // le son est joué par l'appli
                ch.enableVibration(true)
                nm.createNotificationChannel(ch)
                builder = Notification.Builder(this, channelId)
            } else {
                builder = Notification.Builder(this)
            }
            val pi = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = builder
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
                .setContentTitle("Batterie à $pct %")
                .setContentText("Pense à débrancher le chargeur.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(1, n)
        } catch (_: Exception) {}
        Toast.makeText(this, "Batterie à $pct %", Toast.LENGTH_LONG).show()
    }

    private fun cycleThreshold() {
        val idx = thresholds.indexOf(threshold)
        threshold = thresholds[(idx + 1) % thresholds.size]
        alerted = false
        updateSettingsText()
    }

    private fun updateSettingsText() {
        alertBtn.text = if (alertOn) "Alerte sonore : activée" else "Alerte sonore : désactivée"
        thresholdBtn.text = "Seuil d'alerte : $threshold % (appuie pour changer)"
    }

    // ---------- Batterie et charge ----------

    private fun updateBatteryUi() {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val mv = i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING
        val volts = mv / 1000.0

        val source = when (plugged) {
            0 -> "Aucune (sur batterie)"
            BatteryManager.BATTERY_PLUGGED_AC -> "Chargeur secteur"
            BatteryManager.BATTERY_PLUGGED_USB -> "Port USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Sans fil"
            else -> "Autre"
        }
        val statusText = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "En charge"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Décharge"
            BatteryManager.BATTERY_STATUS_FULL -> "Pleine"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Ne charge pas"
            else -> "Inconnu"
        }
        val health = when (i?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Bonne"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Surchauffe"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Morte"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Surtension"
            BatteryManager.BATTERY_HEALTH_COLD -> "Froide"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Défaillance"
            else -> "Inconnue"
        }
        val tech = i?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "?"

        batteryText.text = ("Statut : %s\nSource : %s\nNiveau : %d %%\nSanté : %s\n" +
            "Technologie : %s\nTempérature : %.1f °C\nTension : %.3f V\n\n" +
            "Modèle : %s\nAndroid : %s")
            .format(statusText, source, pct, health, tech, temp, volts, Build.MODEL, Build.VERSION.RELEASE)

        checkAlert(pct, plugged)

        val battLine = (if (pct >= 0) "Batterie : $pct %" else "Batterie : ?") +
            " · %.1f °C".format(temp)

        if (plugged == 0) {
            setBackdrop(Color.parseColor("#F5F5F5"))
            banner.background = roundBg(Color.parseColor("#757575"))
            banner.setTextColor(Color.WHITE)
            banner.text = "Aucun chargeur branché"
            powerText.text = "Branche le chargeur avec le câble à tester.\n\n$battLine"
            return
        }

        // Courant en µA (certains téléphones donnent des mA) ; le signe varie selon les marques
        var raw = abs(bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toDouble())
        if (raw < 10_000) raw *= 1000.0
        val amps = raw / 1_000_000.0
        val watts = volts * amps
        if (charging) maxWatts = max(maxWatts, watts)

        val speed = when {
            watts < 5 -> "très lente"
            watts < 10 -> "lente"
            watts < 18 -> "normale"
            watts < 30 -> "rapide"
            else -> "très rapide"
        }

        // Temps restant estimé (approximatif, la charge ralentit vers 100 %)
        var eta = "—"
        var counter = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toDouble()
        if (counter in 1.0..99_999.0) counter *= 1000.0
        if (charging && counter > 0 && pct in 1..99 && raw > 0) {
            val hours = (counter * 100.0 / pct - counter) / raw
            val min = (hours * 60).toInt()
            if (min in 1..1440) eta = "≈ %d h %02d min".format(min / 60, min % 60)
        }

        if (charging) {
            setBackdrop(Color.parseColor("#E3F4E5"))
            banner.background = roundBg(Color.parseColor("#2E7D32"))
            banner.setTextColor(Color.WHITE)
            banner.text = "⚡ EN CHARGE · %.1f W".format(watts)
        } else {
            setBackdrop(Color.parseColor("#FFF4D6"))
            banner.background = roundBg(Color.parseColor("#F9A825"))
            banner.setTextColor(Color.parseColor("#212121"))
            banner.text = "🔌 Branché, ne charge pas (batterie pleine ?)"
        }

        powerText.text = "%.1f W maintenant (%s)\n%.2f A · %.2f V\nMaximum observé : %.1f W\nSource : %s\n\n%s\nTemps restant : %s"
            .format(watts, speed, amps, volts, maxWatts, source, battLine, eta)

        // Journal pour l'export (un point toutes les 5 secondes)
        pollCount++
        if (charging && pollCount % 5 == 0) {
            log.add(
                String.format(
                    Locale.US, "%s,%.2f,%.2f,%.3f,%d,%.1f",
                    SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()), watts, amps, volts, pct, temp
                )
            )
            if (log.size > 3000) log.removeAt(0)
        }
    }

    // ---------- Câble de données ----------

    private fun updateUsb() {
        val um = getSystemService(Context.USB_SERVICE) as UsbManager
        val sm = getSystemService(Context.STORAGE_SERVICE) as StorageManager

        val devices = um.deviceList.values.map { d ->
            val n = try { d.productName } catch (e: Exception) { null }
            n ?: "Appareil USB (%04x:%04x)".format(d.vendorId, d.productId)
        }

        // On ne regarde les disques que si un vrai appareil USB est branché ; la carte SD est ignorée
        val disks = if (devices.isEmpty()) {
            emptyList()
        } else {
            sm.storageVolumes
                .filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
                .map { it.getDescription(this) }
                .filter { !sdRegex.containsMatchIn(it) }
        }
        diskName = disks.firstOrNull()

        if (devices.isEmpty()) {
            dataStatus.background = roundBg(Color.parseColor("#EEEEEE"))
            dataStatus.text = "Aucun appareil USB détecté.\n" +
                "Branche un SSD ou une clé rapide avec le câble à tester."
        } else {
            dataStatus.background = roundBg(Color.parseColor("#BBDEFB"))
            val sb = StringBuilder("🔌 Câble de données branché\n")
            devices.forEach { sb.append("Appareil : ").append(it).append('\n') }
            if (disks.isEmpty()) {
                sb.append("Aucun disque monté pour l'instant.")
            } else {
                disks.forEach { sb.append("Disque : ").append(it).append('\n') }
            }
            dataStatus.text = sb.toString().trim()
        }
    }

    // ---------- Test de vitesse ----------

    private fun updateSizeText() {
        sizeBtn.text = "Taille du test : ${sizes[sizeIdx]} Mo (appuie pour changer)"
    }

    private fun cycleSize() {
        if (busy) return
        sizeIdx = (sizeIdx + 1) % sizes.size
        updateSizeText()
    }

    private fun pickFolder() {
        if (busy) return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        @Suppress("DEPRECATION")
        startActivityForResult(i, reqTree)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            reqTree -> runSpeedTest(uri)
            reqExport -> writeExport(uri)
        }
    }

    private fun show(msg: String) = runOnUiThread { speedText.text = msg }

    private fun runSpeedTest(tree: Uri) {
        val testMb = sizes[sizeIdx]
        val disk = diskName
        busy = true
        pickBtn.isEnabled = false
        pickBtn.alpha = 0.5f
        thread {
            var doc: Uri? = null
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree)
                )
                doc = DocumentsContract.createDocument(
                    contentResolver, parent, "application/octet-stream", "cable_test.bin"
                ) ?: error("Impossible de créer le fichier de test")

                val buf = ByteArray(1 shl 20).also { java.util.Random(1).nextBytes(it) }

                // Écriture
                show("Écriture de $testMb Mo en cours…")
                var t0 = SystemClock.elapsedRealtime()
                val pfdW = contentResolver.openFileDescriptor(doc, "w")!!
                ParcelFileDescriptor.AutoCloseOutputStream(pfdW).use { out ->
                    repeat(testMb) { out.write(buf) }
                    out.flush()
                    try { out.fd.sync() } catch (_: Exception) {}
                }
                val writeMs = SystemClock.elapsedRealtime() - t0

                // Lecture
                show("Lecture en cours…")
                t0 = SystemClock.elapsedRealtime()
                val pfdR = contentResolver.openFileDescriptor(doc, "r")!!
                ParcelFileDescriptor.AutoCloseInputStream(pfdR).use { inp ->
                    while (inp.read(buf) != -1) { /* lecture seule */ }
                }
                val readMs = SystemClock.elapsedRealtime() - t0

                val bytesMb = testMb * 1.048576
                val w = bytesMb / (writeMs / 1000.0)
                val r = bytesMb / (readMs / 1000.0)
                val best = max(w, r)
                val verdict = when {
                    best < 50 -> "USB 2.0 : câble (ou port/disque) limité à ~480 Mbit/s"
                    best < 250 -> "USB 3.x mais lent : câble, disque ou port peut limiter"
                    else -> "USB 3.x rapide : câble OK pour les hauts débits"
                }
                val summary = (if (disk != null) "Disque : $disk\n" else "") +
                    "Écriture : %.0f Mo/s\nLecture : %.0f Mo/s\n%s".format(w, r, verdict)
                lastSpeed = summary
                show(
                    summary + "\n\nLa lecture peut être surestimée (cache). " +
                        "Le disque lui-même peut aussi limiter : utilise un SSD rapide connu " +
                        "pour juger le câble."
                )
            } catch (e: Exception) {
                show("Erreur : ${e.message}")
            } finally {
                try { doc?.let { DocumentsContract.deleteDocument(contentResolver, it) } } catch (_: Exception) {}
                runOnUiThread {
                    busy = false
                    pickBtn.isEnabled = true
                    pickBtn.alpha = 1f
                }
            }
        }
    }

    // ---------- Partage et export ----------

    private fun shareResults() {
        val txt = "Test câble USB-C ($owner)\n" +
            "Charge max observée : %.1f W\n".format(maxWatts) +
            (if (lastSpeed.isNotEmpty()) lastSpeed else "Test de données non effectué")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, txt)
        }
        startActivity(Intent.createChooser(send, "Partager"))
    }

    private fun buildCsv(): String {
        val sb = StringBuilder()
        sb.append("# Test câble USB-C - $owner\n")
        sb.append("# Date : ")
            .append(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()))
            .append('\n')
        sb.append(String.format(Locale.US, "# Charge max observee (W) : %.2f\n", maxWatts))
        if (lastSpeed.isNotEmpty()) {
            lastSpeed.lines().forEach { sb.append("# ").append(it).append('\n') }
        }
        sb.append("heure,watts,amperes,volts,batterie_pct,temp_c\n")
        log.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }

    private fun exportCsv() {
        val name = "cabletest_" +
            SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) + ".csv"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, reqExport)
    }

    private fun writeExport(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(buildCsv().toByteArray()) }
            Toast.makeText(this, "Fichier enregistré", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Erreur : ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
