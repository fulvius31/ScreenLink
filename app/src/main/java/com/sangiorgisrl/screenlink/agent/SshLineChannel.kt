package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.ChannelExec
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One SSH exec channel used as a bidirectional line protocol.
 *
 * The channel is opened by [com.sangiorgisrl.screenlink.ssh.SshClient.openExecChannel]
 * with no PTY. This wrapper owns:
 *  - a bounded UTF-8 line reader (a remote process cannot make the app allocate an
 *    unbounded String),
 *  - a concurrently drained stderr pipe (an unread pipe can block the process),
 *  - a synchronized writer so JSONL requests cannot interleave.
 *
 * It deliberately does NOT own the SSH session; the agent runner does.
 */
class SshLineChannel(
    private val channel: ChannelExec,
    private val maxLineChars: Int = 1_048_576,
    private val maxStderrChars: Int = 16_384,
) {

    private val stdin: OutputStream = channel.outputStream
    private val stdout: InputStream = channel.inputStream
    private val stderr: InputStream = channel.errStream
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val stderrTail = StringBuilder()
    private val stderrLock = Any()
    private var readerThread: Thread? = null
    private var stderrThread: Thread? = null

    val isOpen: Boolean get() = !closed.get() && channel.isConnected

    /**
     * Start the stdout reader. [onLine] is called on a background thread, once per
     * complete newline-delimited line. [onError] receives malformed/overlong input
     * and transport failures. [onClosed] fires exactly once when stdout reaches EOF
     * or the reader stops.
     */
    fun startReader(
        onLine: (String) -> Unit,
        onError: (String) -> Unit,
        onClosed: () -> Unit,
    ) {
        if (readerThread != null) return
        readerThread = Thread({
            try {
                readLines(stdout, onLine, onError)
            } catch (e: Exception) {
                if (!closed.get()) onError(e.message ?: "agent output stream closed")
            } finally {
                onClosed()
            }
        }, "screenlink-agent-stdout").apply {
            isDaemon = true
            start()
        }
        stderrThread = Thread({
            try {
                drainStderr(stderr)
            } catch (_: Exception) {
                // The tail is diagnostic only; a broken stderr pipe is not fatal.
            }
        }, "screenlink-agent-stderr").apply {
            isDaemon = true
            start()
        }
    }

    /** Send one protocol line (JSONL/JSON-RPC). Throws if the channel is gone. */
    fun sendLine(line: String) {
        if (closed.get()) throw IllegalStateException("agent channel is closed")
        synchronized(writeLock) {
            try {
                stdin.write(line.toByteArray(StandardCharsets.UTF_8))
                stdin.write('\n'.code)
                stdin.flush()
            } catch (e: Exception) {
                throw IllegalStateException("agent stdin is closed", e)
            }
        }
    }

    /** Last bounded stderr text, useful when the process exits with a protocol error. */
    fun stderrTail(): String = synchronized(stderrLock) { stderrTail.toString() }

    /** Remote exit status, or -1 until the channel has closed. */
    fun exitStatus(): Int = channel.exitStatus

    /**
     * The stdout reader sees EOF before JSch necessarily processes the
     * `exit-status` packet. Wait briefly for that packet so a clean `exit 0`
     * is not misreported as a transport failure. Called only from the reader's
     * onClosed path, so blocking this background thread is safe.
     */
    fun awaitExitStatus(timeoutMs: Long = 2_000L): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val status = channel.exitStatus
            if (status != -1 || channel.isClosed) return status
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return channel.exitStatus
            }
        }
        return channel.exitStatus
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stdin.close() }
        runCatching { channel.disconnect() }
        readerThread?.interrupt()
        stderrThread?.interrupt()
        readerThread = null
        stderrThread = null
    }

    private fun readLines(
        input: InputStream,
        onLine: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
            val buffer = CharArray(8192)
            val line = StringBuilder()
            var overflow = false
            while (!closed.get()) {
                val n = reader.read(buffer)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = buffer[i]
                    if (c == '\n') {
                        if (overflow) {
                            onError("agent emitted an overlong line (> $maxLineChars characters)")
                        } else {
                            val text = line.toString().trimEnd('\r')
                            if (text.isNotEmpty()) onLine(text)
                        }
                        line.setLength(0)
                        overflow = false
                    } else if (!overflow) {
                        line.append(c)
                        if (line.length > maxLineChars) {
                            overflow = true
                            line.setLength(0)
                        }
                    }
                }
            }
            if (overflow) {
                if (!closed.get()) {
                    onError("agent emitted an overlong line (> $maxLineChars characters)")
                }
            } else if (line.isNotEmpty() && !closed.get()) {
                val text = line.toString().trimEnd('\r')
                if (text.isNotEmpty()) onLine(text)
            }
        }
    }

    private fun drainStderr(input: InputStream) {
        InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
            val buffer = CharArray(4096)
            while (!closed.get()) {
                val n = reader.read(buffer)
                if (n < 0) break
                synchronized(stderrLock) {
                    stderrTail.append(buffer, 0, n)
                    if (stderrTail.length > maxStderrChars) {
                        stderrTail.delete(0, stderrTail.length - maxStderrChars)
                    }
                }
            }
        }
    }
}
