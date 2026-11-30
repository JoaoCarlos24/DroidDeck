package com.droiddeck.launcher.stores.xbox

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/** Runs a Playden action off the main thread and shows its outcome. */
internal object PlaydenUi {
    fun run(context: Context, action: () -> String) {
        val app = context.applicationContext
        Thread({
            val message = runCatching(action).fold({ it }, { it.message ?: "PS5 action failed" })
            Handler(Looper.getMainLooper()).post { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
        }, "playden-action").start()
    }
}
