package elvi.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import elvi.core.ElviApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private lateinit var host: ElviApplication
    private lateinit var app: ElviApp
    private lateinit var ui: Ui
    private lateinit var scope: CoroutineScope
    private lateinit var status: TextView
    private lateinit var content: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val sections = buildSections()
    private var renderQueued = false
    private var askedSetup = false
    private var busy = false // ein Änderungsablauf ist offen

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = application as ElviApplication
        app = host.app
        ui = Ui(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        status = TextView(this).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setTextColor(Color.WHITE)
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(ScrollView(this@MainActivity).apply { addView(content) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        render()
    }

    override fun onStart() {
        super.onStart()
        host.listener = ::scheduleRender
        if (!hasPermissions()) {
            requestPermissions(neededPermissions(), REQUEST_PERMISSIONS)
        } else {
            resumeLink()
        }
        render()
    }

    override fun onStop() {
        // Ohne offene Änderungen die Verbindung nicht im Hintergrund halten.
        if (app.link.pendingWrites().isEmpty()) app.link.setPaused(true)
        host.listener = {}
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel() // schließt offene Dialoge
        super.onDestroy()
    }

    private fun resumeLink() {
        if (!app.userPaused) app.link.setPaused(false)
        if (!askedSetup) {
            askedSetup = true
            main.post { firstSetup() }
        }
    }

    private fun firstSetup() {
        if (app.link.code.isEmpty()) {
            launchEdit { askCode(); if (app.address.isEmpty()) chooseBox(ui, app) }
        } else if (app.address.isEmpty()) {
            launchEdit { chooseBox(ui, app) }
        } else {
            app.refreshAll()
        }
    }

    private suspend fun askCode() {
        val code = ui.prompt("10-stellige Installations-/Sicherheitskennung der Box", app.link.code, secret = true).trim()
        if (code.isNotEmpty()) app.setCode(code)
    }

    // ---------- Berechtigungen ----------
    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        if (hasPermissions()) {
            resumeLink()
        } else {
            ui.info("Berechtigung fehlt",
                "Ohne Bluetooth-Berechtigung („Geräte in der Nähe“, unter Android 11 und älter „Standort“) " +
                    "kann die App die Box nicht finden. Bitte in den App-Einstellungen erlauben.")
        }
    }

    // ---------- Anzeige ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun scheduleRender() {
        if (renderQueued) return
        renderQueued = true
        main.postDelayed({ renderQueued = false; render() }, 100)
    }

    private fun render() {
        val link = app.link
        val pending = link.pendingWrites().size
        status.text = buildString {
            append(link.state)
            if (app.address.isNotEmpty()) append("  ·  ").append(app.address)
            if (pending > 0) append("\n$pending Änderung(en) vorgemerkt")
            link.current?.let { append("\nlaufend: ${it.label}") }
            if (app.rebootNeeded) append("\nNeustart der Box nötig (Menü)")
        }
        status.setBackgroundColor(when {
            link.online -> Color.parseColor("#1F7A4D")
            link.authFailed || link.blocked != null -> Color.parseColor("#B3261E")
            else -> Color.parseColor("#6B6B6B")
        })

        content.removeAllViews()
        for (section in sections) {
            content.addView(TextView(this).apply {
                text = section.title.uppercase()
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#1F7A4D"))
                setPadding(dp(16), dp(18), dp(16), dp(4))
            })
            for (row in section.rows) content.addView(rowView(row))
        }
    }

    private fun rowView(row: Row): View {
        val shown = row.show(app)
        val stale = row.names.isNotEmpty() && row.names.none { it in app.fresh } && row.names.any { app.values.containsKey(it) }
        val waiting = row.names.firstNotNullOfOrNull { name ->
            val eff = app.effective(name)
            if (eff != null && eff != app.value(name)) name else null
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isClickable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            addView(TextView(context).apply {
                text = row.label
                textSize = 12f
                setTextColor(Color.parseColor("#6B6B6B"))
            })
            addView(TextView(context).apply {
                text = shown + if (stale) "  (alter Stand)" else ""
                textSize = 16f
                setTextColor(if (stale) Color.parseColor("#8A8A8A") else Color.BLACK)
            })
            if (waiting != null) {
                addView(TextView(context).apply {
                    text = "vorgemerkt: ${app.effective(waiting)}"
                    textSize = 12f
                    setTextColor(Color.parseColor("#B26A00"))
                })
            }
            setOnClickListener { onRow(row) }
        }
    }

    private fun onRow(row: Row) {
        val edit = row.edit
        if (edit != null) {
            if (row.label != "Box" && app.address.isEmpty()) {
                ui.toast("Erst eine Box wählen")
                return
            }
            launchEdit { edit(ui, app) }
        } else {
            // reine Anzeige: neu lesen
            for (name in row.names) when (name) {
                in ElviApp.STATUS_QUERIES -> app.readStatus(name)
                "conninfo" -> app.readConnectionInfo()
                else -> app.readKey(name)
            }
        }
    }

    /** Startet einen Dialogablauf; Eingabefehler erscheinen als Hinweis, Abbrechen bleibt still. */
    private fun launchEdit(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                // abgebrochen
            } catch (e: IllegalArgumentException) {
                ui.toast(e.message ?: "Ungültige Eingabe")
            } catch (e: Exception) {
                ui.toast("${e.javaClass.simpleName}: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    // ---------- Menü ----------
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        for ((id, title) in MENU) menu.add(Menu.NONE, id, id, title)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(M_PAUSE)?.title = if (app.userPaused) "Verbindung fortsetzen" else "Verbindung pausieren"
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            M_REFRESH -> {
                if (app.address.isEmpty()) launchEdit { chooseBox(ui, app) } else {
                    if (!app.userPaused) app.link.setPaused(false) // hebt auch einen Halt auf
                    app.refreshAll()
                }
            }
            M_BOX -> launchEdit { chooseBox(ui, app) }
            M_CODE -> launchEdit { askCode() }
            M_BLINK -> if (requireBox()) app.blink()
            M_REBOOT -> if (requireBox()) launchEdit {
                ui.confirm("Box neu starten?", "Die Verbindung bricht kurz ab.", true)
                app.reboot()
            }
            M_DISCARD -> {
                val n = app.link.cancelWrites()
                ui.toast(if (n > 0) "$n vorgemerkte Änderung(en) verworfen" else "Nichts vorgemerkt")
            }
            M_PAUSE -> {
                app.userPaused = !app.userPaused
                app.link.setPaused(app.userPaused)
            }
            M_LOG -> showLog()
            M_ABOUT -> ui.info("Hinweise", ABOUT)
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun requireBox(): Boolean {
        if (app.address.isEmpty()) ui.toast("Erst eine Box wählen")
        return app.address.isNotEmpty()
    }

    private fun showLog() {
        val text = app.logs.reversed().joinToString("\n") {
            val mark = when (it.level) { "error" -> "✖ "; "warn" -> "! "; "ok" -> "✔ "; else -> "" }
            "${it.time} $mark${it.text}"
        }.ifEmpty { "(noch nichts)" }
        val view = TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Protokoll")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Schließen", null)
            .setNeutralButton("Mitschnitt teilen") { _, _ -> shareJournal() }
            .show()
    }

    private fun shareJournal() {
        AlertDialog.Builder(this)
            .setTitle("Mitschnitt teilen?")
            .setMessage("Kennung und Passwörter sind geschwärzt, aber Netzwerknamen, MAC- und IP-Adressen, " +
                "Seriennummer und Karten-IDs stehen im Klartext darin. Vorher durchsehen.")
            .setPositiveButton("Teilen") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Elvi-Mitschnitt")
                    putExtra(Intent.EXTRA_TEXT, host.store.journalTail())
                }
                startActivity(Intent.createChooser(send, "Mitschnitt teilen"))
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1
        const val M_REFRESH = 1
        const val M_BOX = 2
        const val M_CODE = 3
        const val M_BLINK = 4
        const val M_REBOOT = 5
        const val M_DISCARD = 6
        const val M_PAUSE = 7
        const val M_LOG = 8
        const val M_ABOUT = 9
        val MENU = listOf(
            M_REFRESH to "Alles neu lesen", M_BOX to "Box suchen / wechseln", M_CODE to "Kennung ändern",
            M_BLINK to "Box blinken lassen", M_REBOOT to "Box neu starten", M_DISCARD to "Vorgemerktes verwerfen",
            M_PAUSE to "Verbindung pausieren", M_LOG to "Protokoll", M_ABOUT to "Hinweise",
        )
        const val ABOUT = "Inoffizielle App. Nicht von EVBox, nicht von EVBox geprüft oder unterstützt. " +
            "„EVBox“ und „Elvi“ sind Marken ihrer Inhaber.\n\n" +
            "Benutzung auf eigene Gefahr, nur an der eigenen Box. Falsche Einstellungen können das Laden " +
            "verhindern, Garantie berühren oder die Elektroinstallation überlasten.\n\n" +
            "Erprobt wurde das Protokoll nur mit der Konsolenversion an einer Box (G4-WIFI, Firmware " +
            "P0420B0420v1). Diese Android-App ist neu und noch an keiner echten Box ausprobiert. Das Firmware-Update wurde nie an einer echten Box ausgeführt. " +
            "Das Firmware-Update der Konsolenversion fehlt hier absichtlich.\n\n" +
            "Die Hersteller-App muss getrennt sein, solange diese App verbunden ist."
    }
}
