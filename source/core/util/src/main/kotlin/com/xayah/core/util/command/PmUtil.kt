package com.xayah.core.util.command

import android.os.Build
import com.xayah.core.util.SymbolUtil.QUOTE
import com.xayah.core.util.model.ShellResult

object Pm {
    private suspend fun execute(vararg args: String): ShellResult = BaseUtil.execute("pm", *args)
    suspend fun install(userId: Int, src: String): ShellResult {
        val full = mutableListOf("install")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) full += "--bypass-low-target-sdk-block"
        full += listOf("--user", "$QUOTE$userId$QUOTE", "-r", "-t", "-d", "$QUOTE$src$QUOTE")
        val result = execute(*full.toTypedArray())
        if (result.code == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return result
        // Some ROMs reject the newer option; retry with the minimal flag set.
        return execute("install", "--user", "$QUOTE$userId$QUOTE", "-r", "-t", "-d", "$QUOTE$src$QUOTE")
    }

    suspend fun clear(userId: Int, packageName: String): ShellResult = run {
        // pm clear --user "$userId" "$packageName"
        execute(
            "clear",
            "--user",
            "$QUOTE$userId$QUOTE",
            "$QUOTE$packageName$QUOTE",
        )
    }

    suspend fun uninstall(userId: Int, packageName: String): ShellResult = run {
        // pm uninstall --user "$userId" "$packageName"
        execute(
            "uninstall",
            "--user",
            "$QUOTE$userId$QUOTE",
            "$QUOTE$packageName$QUOTE",
        )
    }

    object Install {
        private val SESSION = Regex("""\[(\d+)]""")

        suspend fun create(userId: Int): ShellResult {
            suspend fun attempt(withFlag: Boolean): ShellResult {
                val args = mutableListOf("install-create")
                if (withFlag) args += "--bypass-low-target-sdk-block"
                args += listOf("--user", "$QUOTE$userId$QUOTE", "-r", "-t", "-d")
                val result = execute(*args.toTypedArray())
                val session = result.out.asReversed().firstNotNullOfOrNull { line ->
                    SESSION.find(line)?.groupValues?.get(1)
                        ?: line.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                }
                if (result.code == 0 && session != null) {
                    return ShellResult(0, result.input, listOf(session))
                }
                if (result.code == 0) return ShellResult(-1, result.input, result.out)
                return result
            }
            val full = attempt(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            if (full.code == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return full
            return attempt(false)
        }

        suspend fun write(session: String, srcName: String, src: String): ShellResult = run {
            // pm install-write "$session" "$srcDir" "$src"
            execute(
                "install-write",
                "$QUOTE$session$QUOTE",
                "$QUOTE$srcName$QUOTE",
                "$QUOTE$src$QUOTE",
            )
        }

        suspend fun commit(session: String): ShellResult = run {
            // pm install-commit "$session"
            execute(
                "install-commit",
                "$QUOTE$session$QUOTE",
            )
        }
    }
}
