package com.jtn.frigateviewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

/** Static launcher shortcuts clear their task. Forward them from a separate task into the existing viewer. */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(viewerIntent(this, intent))
        finish()
    }

    internal companion object {
        fun viewerIntent(context: Context, shortcut: Intent): Intent = Intent(context, MainActivity::class.java).apply {
            action = ShortcutTarget.from(shortcut)?.takeUnless { it.needsCameras }?.action ?: Intent.ACTION_MAIN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }
}
