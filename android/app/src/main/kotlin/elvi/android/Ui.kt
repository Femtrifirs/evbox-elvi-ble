package elvi.android

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Dialoge als Suspend-Funktionen, damit sich die Abläufe so lesen wie in der Konsolenversion:
 * Abbrechen beendet den Ablauf (Coroutine wird abgebrochen), Eingabefehler sind
 * [IllegalArgumentException].
 */
class Ui(val activity: Activity) {
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    suspend fun prompt(title: String, default: String = "", secret: Boolean = false): String =
        suspendCancellableCoroutine { cont ->
            val input = EditText(activity).apply {
                setText(default)
                setSelection(default.length)
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or
                    (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            }
            val box = FrameLayout(activity).apply {
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("OK") { _, _ -> cont.resume(input.text.toString()) }
                .setNegativeButton("Abbrechen") { _, _ -> cont.cancel() }
                .setOnCancelListener { cont.cancel() }
                .create()
            cont.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    suspend fun <T> choose(title: String, options: List<Pair<T, String>>): T =
        suspendCancellableCoroutine { cont ->
            val dialog = AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(options.map { it.second }.toTypedArray()) { _, i -> cont.resume(options[i].first) }
                .setNegativeButton("Abbrechen") { _, _ -> cont.cancel() }
                .setOnCancelListener { cont.cancel() }
                .create()
            cont.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    /** Ja bestätigt; alles andere bricht den Ablauf ab. [danger] verlangt ein deutliches "Ja, wirklich". */
    suspend fun confirm(question: String, warning: String = "", danger: Boolean = false) {
        if (!yesNo(question, warning, danger)) throw CancellationException("abgebrochen")
    }

    suspend fun yesNo(question: String, warning: String = "", danger: Boolean = false): Boolean =
        suspendCancellableCoroutine { cont ->
            val dialog = AlertDialog.Builder(activity)
                .setTitle(question)
                .apply { if (warning.isNotEmpty()) setMessage(warning) }
                .setPositiveButton(if (danger) "Ja, wirklich" else "Ja") { _, _ -> cont.resume(true) }
                .setNegativeButton("Nein") { _, _ -> cont.resume(false) }
                .setOnCancelListener { cont.resume(false) }
                .create()
            cont.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    /** Zeigt einen Wartedialog, solange [block] läuft. */
    suspend fun <T> busy(message: String, block: suspend () -> T): T {
        val row = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(ProgressBar(activity))
            addView(TextView(activity).apply { text = message; setPadding(dp(16), 0, 0, 0); textSize = 16f })
        }
        val dialog: Dialog = AlertDialog.Builder(activity).setView(row).setCancelable(false).create()
        dialog.show()
        try {
            return block()
        } finally {
            dialog.dismiss()
        }
    }

    fun toast(text: String) {
        android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()
    }

    fun info(title: String, text: String) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }
}
