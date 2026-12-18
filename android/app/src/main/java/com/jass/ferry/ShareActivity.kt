package com.jass.ferry

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.IntentCompat

/** Handles "Share → Send to PC" from any app, then gets out of the way. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as FerryApp
        if (app.store.pairing.value == null) {
            Toast.makeText(this, "Pair Ferry with your PC first", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java)); finish(); return
        }
        val items = mutableListOf<Outgoing>()
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        for (u in uris) {
            // Keep read access after this screen closes so the background upload can finish.
            runCatching { grantUriPermission(packageName, u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            items += Outgoing(uri = u.toString())
        }
        if (uris.isEmpty()) intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { items += Outgoing(text = it) }
        if (items.isEmpty()) Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
        else {
            Transfers.send(this, items)
            Toast.makeText(this, if (items.size == 1) "Sending to your PC…" else "Sending ${items.size} items to your PC…", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
