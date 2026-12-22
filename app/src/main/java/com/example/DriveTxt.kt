package com.example

import android.content.Context
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.google.android.gms.auth.api.signin.GoogleSignIn
import java.util.concurrent.Executors

/** Uploads note text to Google Drive. upload() and autoBackup() are safe to call from any screen. */
object DriveTxt {
    private val executor = Executors.newSingleThreadExecutor()

    fun account(c: Context) = GoogleSignIn.getLastSignedInAccount(c)?.account

    fun baseName(pdfName: String) =
        pdfName.replace(Regex("(?i)\\.pdf$"), "").replace(Regex("[\\\\/:*?\"<>|]"), "_")

    /** Blocking. Same file name is updated, not duplicated. */
    fun upload(c: Context, fileName: String, text: String) {
        DriveBackup.uploadText(c, account(c) ?: error("আগে Settings থেকে Google Drive Connect করুন"), fileName, text)
    }

    fun autoBackup(context: Context, notes: List<Pair<String, String>>) {
        val c = context.applicationContext
        if (account(c) == null) return
        executor.execute {
            val prefs = c.getSharedPreferences("drive_txt", Context.MODE_PRIVATE)
            for ((pdf, text) in notes) {
                if (text.isBlank()) continue
                val file = baseName(pdf) + ".txt"
                val stamp = "${text.length}:${text.hashCode()}"
                if (prefs.getString(file, null) == stamp) continue
                try {
                    upload(c, file, text)
                    prefs.edit().putString(file, stamp).apply()
                } catch (e: Exception) {
                    e.printStackTrace() // retried on next app open/close
                }
            }
        }
    }
}

@Composable
fun DriveNameDialog(pdfName: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val base = DriveTxt.baseName(pdfName)
    var value by remember { mutableStateOf(TextFieldValue("$base.txt", TextRange(0, base.length))) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save to Google Drive") },
        text = { OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text("ফাইলের নাম") }) },
        confirmButton = {
            TextButton(onClick = {
                val n = value.text.trim()
                if (n.isNotEmpty()) onSave(if (n.endsWith(".txt", true)) n else "$n.txt")
            }) { Text("Upload") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
