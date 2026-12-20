package com.example.cabletest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

class MainActivity : Activity() {

    private val owner = "ButMed" // ton nom affiché dans l'appli
    private val blue = Color.parseColor("#1976D2")

    private lateinit var scroll: ScrollView
    private lateinit var banner: TextView
    private lateinit var powerText: TextView
    private lateinit var dataStatus: TextView
    private lateinit var speedText: TextView
    private lateinit var pickBtn: Button
    private lateinit var sizeBtn: Button

    private val handler = Handler(Looper.getMainLooper())
    private var maxWatts = 0.0
    private var diskName: String? = null
    private var lastSpeed = ""
    private var busy = false

    private val reqTree = 42
    private val sizes = intArrayOf(128, 256, 512, 1024)
    private var sizeIdx = 1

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

    private fun blueButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        background = roundBg(blue)
        layoutParams = mw().apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun setBackdrop(color: Int) {
        scroll.setBackgroundColor(color)
        window.statusBarColor = color
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(16)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(32), pad, pad)
        }

        root.addView(tv(26f, true).apply { text = "Test câble USB-C" })
        root.addView(tv(14f).apply { text = "par $owner" })

        banner = tv(20f, true).apply {
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        root.addView(banner, mw().apply { topMargin = dp(12) })

        root.addView(tv(20f, true).apply { text = "1. Puissance de charge" }, mw().apply { topMargin = dp(12) })
        powerText = tv(16f)
        root.addView(powerText)
        root.addView(tv(12f).apply {
            setTextColor(Color.parseColor("#616161"))
            text = "Puissance mesurée côté batterie : le chargeur fournit un peu plus. " +
                "Pour un test fiable : batterie sous 50 %, écran éteint. " +
                "Compare plusieurs câbles avec le même chargeur."
        })
        root.addView(blueButton("Remettre le maximum à zéro") { maxWatts = 0.0 })

        root.addView(tv(20f, true).apply { text = "2. Vitesse de données" }, mw().apply { topMargin = dp(20) })
        dataStatus = tv(16f).apply { setPadding(pad, pad, pad, pad) }
        root.addView(dataStatus, mw())

        sizeBtn = blueButton("") { cycleSize() }
        root.addView(sizeBtn)
        pickBtn = blueButton("Choisir le disque et lancer le test") { pickFolder() }
        root.addView(pickBtn)
        speedText = tv(16f)
        root.addView(speedText)

        root.addView(blueButton("Partager les résultats") { shareResults() })
        root.addView(blueButton("Quitter") { finishAffinity() })

        root.addView(tv(12f).apply {
            setTextColor(Color.parseColor("#616161"))
            gravity = Gravity.CENTER
            text = "Application créée par $owner"
        }, mw().apply { topMargin = dp(16) })

        scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        updateSizeText()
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
            updatePower()
            updateUsb()
            handler.postDelayed(this, 1000)
        }
    }

    // ---------- Charge ----------

    private fun updatePower() {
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

        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "Chargeur secteur"
            BatteryManager.BATTERY_PLUGGED_USB -> "Port USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Sans fil"
            else -> "Autre"
        }

        // Courant en µA (certains téléphones donnent des mA) ; le signe varie selon les marques
        var raw = abs(bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toDouble())
        if (raw < 10_000) raw *= 1000.0
        val amps = raw / 1_000_000.0
        val volts = mv / 1000.0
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
    }

    // ---------- Câble de données ----------

    private fun updateUsb() {
        val um = getSystemService(Context.USB_SERVICE) as UsbManager
        val sm = getSystemService(Context.STORAGE_SERVICE) as StorageManager

        val devices = um.deviceList.values.map { d ->
            val n = try { d.productName } catch (e: Exception) { null }
            n ?: "Appareil USB (%04x:%04x)".format(d.vendorId, d.productId)
        }
        val disks = sm.storageVolumes
            .filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
            .map { it.getDescription(this) }
        diskName = disks.firstOrNull()

        if (devices.isEmpty() && disks.isEmpty()) {
            dataStatus.background = roundBg(Color.parseColor("#EEEEEE"))
            dataStatus.text = "Aucun appareil de données détecté.\n" +
                "Branche un SSD ou une clé rapide avec le câble à tester."
        } else {
            dataStatus.background = roundBg(Color.parseColor("#BBDEFB"))
            val sb = StringBuilder("🔌 Câble de données branché\n")
            devices.forEach { sb.append("Appareil : ").append(it).append('\n') }
            disks.forEach { sb.append("Disque : ").append(it).append('\n') }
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
        if (requestCode == reqTree && resultCode == RESULT_OK) {
            data?.data?.let { runSpeedTest(it) }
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

    // ---------- Partage ----------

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
}
