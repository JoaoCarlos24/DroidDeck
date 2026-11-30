package com.droiddeck.launcher.stores.xbox

import android.content.Context
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoresState
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Playden (PS5): a console on the same network plays Xbox games installed here.
 *
 * Export writes playden-xbox.* into the game folder (nothing is decrypted); the folder
 * is then copied to the console. While the bridge runs, the console asks it for the
 * content key at each launch (Microsoft licenses that launch here, with the account
 * that never leaves this device) and reaches xodus-service for XGameRuntime.
 */
internal object PlaydenBridge {
    const val PORT = 47990
    private val lock = Any()
    private var service: Xodus.Child? = null
    private var bridge: Xodus.Child? = null

    /** Observed by the detail page's PS5 button. */
    val active = androidx.compose.runtime.mutableStateOf(false)

    /** The phone's IPv4 address on Wi-Fi or Ethernet, as the console reaches it. */
    fun address(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    /** Runs the export and returns its report, or throws with the backend's reason. */
    fun export(app: Context, game: InstalledStoreGame): String {
        val host = address() ?: error("Connect the phone to the same Wi-Fi as the PS5 first")
        val args = mutableListOf("playden-export", StoreInstallRoot.guestPathForXodus(app, game.folder), "--bridge-host", host)
        game.sidecar.exe.takeIf { it.isNotBlank() }?.let { args += listOf("--exe", it.replace('\\', '/')) }
        Xodus.start(app, args).use { child ->
            val output = StringBuilder()
            val errors = StringBuilder()
            val readers = listOf(child.process.inputStream to output, child.process.errorStream to errors).map { (stream, sink) ->
                Thread({ runCatching { stream.bufferedReader().forEachLine { synchronized(sink) { sink.appendLine(it) } } } },
                    "playden-export").apply { start() }
            }
            check(child.process.waitFor(120, TimeUnit.SECONDS)) { "The PS5 export timed out" }
            readers.forEach { it.join(3000) }
            check(child.process.exitValue() == 0) { errors.toString().trim().lines().lastOrNull()?.take(300) ?: "The PS5 export failed" }
            val copied = copyRuntime(app, game)
            return output.toString().trim() + "\nXGameRuntime DLLs copied: $copied" +
                "\n\nCopy this folder to the PS5: ${game.folder.path}"
        }
    }

    /**
     * The console's Wine has no XGameRuntime of its own. Nexus's x86_64 build (the one this
     * app stages for its own launches) goes beside the exported program, where Windows looks
     * first; the console loads it ahead of its builtins.
     */
    private fun copyRuntime(app: Context, game: InstalledStoreGame): Int {
        val entry = File(game.folder, "playden-xbox.manifest").readLines()
            .firstOrNull { it.startsWith("entry\t") }?.removePrefix("entry\t") ?: error("The export wrote no entry")
        val target = File(game.folder, entry).parentFile ?: game.folder
        check(target.canonicalPath.startsWith(game.folder.canonicalPath)) { "Unexpected program path $entry" }
        val source = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), Xodus.DIR.removePrefix("/") + "/windows")
        var copied = 0
        for (name in listOf("xgameruntime.dll", "winhttp.dll", "libnghttp2.dll", "wintypes.dll", "windows.web.dll", "twinapi.appcore.dll")) {
            val dll = File(source, name)
            if (!dll.isFile) continue
            dll.copyTo(File(target, name), overwrite = true)
            copied++
        }
        check(copied > 0) { "The Xbox runtime DLLs are missing from the Xbox components; update them and export again" }
        return copied
    }

    /** Starts xodus-service and the bridge for the signed-in account; idempotent. */
    fun start(app: Context): String = synchronized(lock) {
        if (bridge?.process?.isAlive == true) return "PS5 bridge running on ${address() ?: "?"}:$PORT"
        stopLocked()
        val account = StoreAccounts.signedInAs(app, Store.XBOX) ?: error("Sign in to Xbox first")
        XboxCredentials.lifecycle(app) { credentials ->
            val socket = XboxRuntime.newServiceSocket(app.filesDir)
            socket.parentFile?.mkdirs()
            val service = Xodus.start(app, emptyList(), service = true, runtimeDirectory = socket.parentFile!!, credentialGeneration = credentials)
            try {
                drain(service, "playden-service")
                val deadline = android.os.SystemClock.elapsedRealtime() + 90_000
                while (!socket.exists() && service.process.isAlive && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
                check(socket.exists() && service.process.isAlive) { "Xbox account service did not become ready" }
                val bridge = Xodus.start(app, listOf("playden-bridge", "--listen", "0.0.0.0:$PORT", "--market", Xodus.market(),
                    "--service-socket", socket.path), credentialGeneration = credentials)
                drain(bridge, "playden-bridge")
                this.service = service
                this.bridge = bridge
                Thread({
                    runCatching { bridge.process.waitFor() }
                    synchronized(lock) { if (this.bridge === bridge) { stopLocked() } }
                }, "playden-bridge-watch").start()
            } catch (e: Exception) {
                service.close()
                throw e
            }
        }
        active.value = true
        StoresState.logLine("Playden: bridge started for $account")
        "PS5 bridge running on ${address() ?: "?"}:$PORT"
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        active.value = false
        val old = listOfNotNull(bridge, service)
        bridge = null
        service = null
        Thread({ old.forEach { runCatching { it.close() } } }, "playden-stop").start()
    }

    private fun drain(child: Xodus.Child, name: String) {
        Xodus.diagnostics(child) { StoresState.logLine("Playden: $it") }
        Thread({ runCatching { child.process.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (input.read(buffer) >= 0) Thread.yield()
        } } }, name).start()
    }

    /** For the UI: is this folder already exported? */
    fun exported(game: InstalledStoreGame): Boolean = File(game.folder, "playden-xbox.manifest").isFile
}
