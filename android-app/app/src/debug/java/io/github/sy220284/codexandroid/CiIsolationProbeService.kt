package io.github.sy220284.codexandroid

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Debug-only experiment: measure actual Android isolation, never execute caller supplied commands. */
class CiIsolationProbeService : Service() {
    // The network probe must execute on a worker thread. A main-thread
    // NetworkOnMainThreadException is not evidence of UID isolation.
    private val worker = HandlerThread("111-isolation-probe").apply { start() }
    private fun attempt(result: Bundle, key: String, operation: () -> Unit) {
        try {
            operation()
            result.putBoolean(key, true)
        } catch (failure: IOException) {
            result.putBoolean(key, false)
            result.putString(key + "Reason", failure.javaClass.simpleName)
        } catch (failure: SecurityException) {
            result.putBoolean(key, false)
            result.putString(key + "Reason", failure.javaClass.simpleName)
        } catch (failure: ErrnoException) {
            result.putBoolean(key, false)
            result.putString(key + "Reason", failure.message)
        }
    }

    /** Fixed APK executable, no caller-supplied command or inherited credentials.
     * Help is deliberately side-effect free; this probes loader/SELinux execution,
     * not whether an isolated executor can yet run a workspace task. */
    private fun packagedExec(name: String): String = runCatching {
        val nativeDir = File(applicationInfo.nativeLibraryDir)
        val binary = File(nativeDir, name)
        val child = ProcessBuilder(binary.absolutePath, "--help")
            .directory(File("/"))
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment()["PATH"] = "/system/bin"
                environment()["LD_LIBRARY_PATH"] = nativeDir.absolutePath
            }.start()
        try {
            if (!child.waitFor(3, TimeUnit.SECONDS)) return@runCatching "timeout"
            // Record only a bounded status, never arbitrary child output.
            "exit=" + child.exitValue()
        } finally {
            child.destroyForcibly()
            child.inputStream.close()
            child.outputStream.close()
            child.errorStream.close()
        }
    }.getOrElse { "unavailable:" + it.javaClass.simpleName }

    @Suppress("DEPRECATION")
    private val receiver = Messenger(Handler(worker.looper) { request ->
        if (request.what != 1 || request.replyTo == null) return@Handler false
        val reply = Message.obtain(null, 2)
        val data = request.data
        data.classLoader = ParcelFileDescriptor::class.java.classLoader
        val path = data.getString("sentinel").orEmpty()
        val fd = data.getParcelable<ParcelFileDescriptor>("fd")
        val output = data.getParcelable<ParcelFileDescriptor>("outputFd")
        val result = Bundle()
        result.putInt("uid", Process.myUid())
        result.putInt("callerUid", request.sendingUid)
        attempt(result, "privateRead") { File(path).readText() }
        attempt(result, "privateWrite") { File(path).writeText("probe-write") }
        attempt(result, "networkConnected") {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", data.getInt("port")), 1000) }
        }
        // Descriptor rights must survive Binder transfer. Never test a real user file.
        requireNotNull(fd)
        attempt(result, "readOnlyWrite") {
            check(Os.write(fd.fileDescriptor, byteArrayOf(88), 0, 1) == 1)
        }
        requireNotNull(output).use { handle ->
            attempt(result, "writeOnlyRead") {
                check(Os.read(handle.fileDescriptor, ByteArray(1), 0, 1) >= 0)
            }
            attempt(result, "delegatedWrite") {
                val bytes = "delegated-probe".toByteArray(Charsets.UTF_8)
                check(Os.write(handle.fileDescriptor, bytes, 0, bytes.size) == bytes.size)
                Os.fsync(handle.fileDescriptor)
            }
        }
        result.putString("descriptor", runCatching {
            requireNotNull(fd)
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.bufferedReader().readText() }
        }.getOrElse { "unavailable:" + it.javaClass.simpleName })
        result.putString("shell", runCatching {
            val child = ProcessBuilder("/system/bin/sh", "-c", "printf isolation-probe").start()
            try {
                if (!child.waitFor(3, TimeUnit.SECONDS)) error("shell timed out")
                check(child.exitValue() == 0)
                child.inputStream.bufferedReader().use { it.readText() }
            } finally { child.destroyForcibly() }
        }.getOrElse { "unavailable:" + it.javaClass.simpleName })
        result.putString("childBoundary", runCatching {
            // The path is a positional argument, never interpolated into the fixed script.
            val script = "set -e; printf 'uid='; /system/bin/id -u; if /system/bin/cat \"\$1\" >/dev/null 2>&1; then printf 'privateRead=true'; else printf 'privateRead=false'; fi"
            val child = ProcessBuilder("/system/bin/sh", "-c", script, "probe", path)
                .redirectErrorStream(true).start()
            try {
                if (!child.waitFor(3, TimeUnit.SECONDS)) error("child boundary probe timed out")
                check(child.exitValue() == 0)
                child.inputStream.bufferedReader().use { it.readText() }
            } finally { child.destroyForcibly() }
        }.getOrElse { "unavailable:" + it.javaClass.simpleName })
        result.putString("coreExec", packagedExec("libcodex_server.so"))
        result.putString("executorExec", packagedExec("libcodex_test_executor.so"))
        attempt(result, "ptyOpen") {
            val descriptor = Os.open("/dev/ptmx", OsConstants.O_RDWR or OsConstants.O_NOCTTY or OsConstants.O_CLOEXEC, 0)
            Os.close(descriptor)
        }
        reply.data = result
        request.replyTo.send(reply)
        true
    })
    override fun onBind(intent: Intent?): IBinder = receiver.binder

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }
}
