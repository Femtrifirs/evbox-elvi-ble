package elvi.android

import android.app.Application
import elvi.core.DEMO_ADDRESS
import elvi.core.DemoBox
import elvi.core.ElviApp
import elvi.core.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Hält die App-Logik am Leben, solange der Prozess läuft (auch beim Drehen des Bildschirms). */
class ElviApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var store: AndroidStore
        private set

    /** Wird von der Oberfläche gesetzt und bei jeder Änderung aufgerufen. */
    var listener: () -> Unit = {}

    /** Vom Benutzer gewollte Pause; bleibt über Aus- und Einblenden der Oberfläche bestehen. */
    var userPaused = false

    val app: ElviApp by lazy {
        val config = store.config()
        val address = config["address"].orEmpty()
        ElviApp(
            transport = if (address.isNotEmpty()) transportFor(address) else null,
            address = address,
            code = config["code"].orEmpty(),
            store = store,
            scope = scope,
            onChange = { listener() },
            scanner = BleScanner(this),
            makeTransport = ::transportFor,
        ).also { it.start() }
    }

    override fun onCreate() {
        super.onCreate()
        store = AndroidStore(this)
    }

    private fun transportFor(address: String): Transport =
        if (address == DEMO_ADDRESS) DemoBox(scope, dropRate = 0.02) else BleTransport(this, address)
}
