package com.dpsmpx.socialmediaimage

import android.content.Context
import android.content.Intent

internal object TermuxIntegration {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "$PACKAGE.permission.RUN_COMMAND"
    private const val EXTRA = "$PACKAGE.RUN_COMMAND_"

    fun command(context: Context, exchange: TermuxExchange, publicKey: String): Intent {
        val script = context.assets.open("smi-enroll.py").bufferedReader().use { it.readText() }
        return Intent("$PACKAGE.RUN_COMMAND")
            .setClassName(PACKAGE, "$PACKAGE.app.RunCommandService")
            .putExtra("${EXTRA}PATH", "\$PREFIX/bin/python3")
            .putExtra("${EXTRA}ARGUMENTS", arrayOf("-c", script, exchange.port.toString(), exchange.nonce, publicKey))
            .putExtra("${EXTRA}BACKGROUND", false)
            .putExtra("${EXTRA}RUNNER", "terminal-session")
            .putExtra("${EXTRA}SESSION_ACTION", "0")
            .putExtra("${EXTRA}COMMAND_LABEL", "Подключение сайта к SocialMediaImage")
    }
}
