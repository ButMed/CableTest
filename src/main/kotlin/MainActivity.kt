package com.example.cabletest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

class MainActivity : Activity() {

    private lateinit var powerText: TextView
    private lateinit var speedText: TextView
    private lateinit var pickBtn: Button

    private val handler = Handler(Looper.getMainLooper())
    private var maxWatts = 0.0

    private val reqTree = 42
    private val testMb = 256 // taille du fichier de test (Mo)

    // ---------- Interface ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun label(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size
            setPadding(0, pad / 2, 0, pad / 2)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        root.addView(label(24f, true).apply { text = "Test câble USB-C" })

        root.addView(label(18f, true).apply { text = "1. Puissance de charge" })
        powerText = label(16f).apply { text = "Branche le chargeur avec le câble à tester." }
        root.addView(powerText)

        root.addView(label(18f, true).apply { text = "2. Vitesse de données" })
        root.addView(label(14f).apply {
            text = "Branche un SSD ou une clé rapide au téléphone avec le câble à tester, " +
                "puis choisis un dossier sur ce disque."
        })
        pickBtn = Button(this).apply {
            text = "Choisir le disque et lancer le test"
            setOnClickListener { pickFolder() }
        }
        root.addView(pickBtn)
        speedText = label(16f)
        root.addView(speedText)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        handler.post(poll)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
    }

    // ---------- Puissance de charge ----------

    private val poll = object : Runnable {
        override fun run() {
            updatePower()
            handler.postDelayed(this, 1000)
        }
    }

    private fun updatePower() {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val mv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        if (plugged == 0) {
            powerText.text = "Pas de charge en cours."
            return
        }

        // Courant en µA (certains téléphones donnent des mA) ; le signe varie selon les marques
        var raw = abs(bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toDouble())
        if (raw < 10_000) raw *= 1000.0
        val amps = raw / 1_000_000.0
        val volts = mv / 1000.0
        val watts = volts * amps
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) maxWatts = max(maxWatts, watts)

        powerText.text = "%.2f W maintenant\n%.2f A, %.2f V (tension batterie)\nMaximum observé : %.2f W\n\n".format(
            watts, amps, volts, maxWatts
        ) + "Valeur côté batterie : la puissance réelle du chargeur est un peu plus élevée. " +
            "Pour un test fiable : batterie sous 50 %, écran éteint."
    }

    // ---------- Vitesse de données ----------

    private fun pickFolder() {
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
        pickBtn.isEnabled = false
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
                show(
                    "Écriture : %.0f Mo/s\nLecture : %.0f Mo/s\n\n%s\n\n".format(w, r, verdict) +
                        "La lecture peut être surestimée (cache). Le disque lui-même peut aussi limiter : " +
                        "utilise un SSD rapide connu pour juger le câble."
                )
            } catch (e: Exception) {
                show("Erreur : ${e.message}")
            } finally {
                try { doc?.let { DocumentsContract.deleteDocument(contentResolver, it) } } catch (_: Exception) {}
                runOnUiThread { pickBtn.isEnabled = true }
            }
        }
    }
}
