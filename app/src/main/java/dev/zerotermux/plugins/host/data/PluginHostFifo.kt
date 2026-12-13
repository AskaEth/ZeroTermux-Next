package dev.zerotermux.plugins.host.data

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The FIFO transport experiment's chosen implementation (see the task's delivery
 * notes): a request/response FIFO pair inside a per-run directory under the
 * plugin's data directory, which every script-hosting runtime already binds into
 * the environment read-write. The guest needs nothing but POSIX shell redirection
 * and `read` — no `socat`, `nc -U` or interpreter — which is what the minimal
 * Alpine rootfs and every other guest are guaranteed to have.
 *
 * Both ends are opened `O_RDWR | O_NONBLOCK` on the app side: the app's own end
 * counts as the peer for both directions, so a guest open never blocks waiting
 * for the app and the app never blocks either. The price is that end-of-file is
 * never observed — a dead script looks like a silent one — so the channel's
 * lifetime is owned by the run, which closes it on script end or timeout.
 */
internal object PluginHostFifo {

    /** The FIFO names inside the per-run channel directory. */
    const val REQUEST_FIFO = "req"
    const val RESPONSE_FIFO = "res"

    val FIFO_MODE = OsConstants.S_IRUSR or OsConstants.S_IWUSR
    val OPEN_FLAGS = OsConstants.O_RDWR or OsConstants.O_NONBLOCK
    const val POLL_MS = 100
    const val READ_CHUNK = 16 * 1024

    /**
     * Creates the channel directory and FIFOs under [dataDir] and opens both ends.
     * [guestDataDir] is the guest path [dataDir] is bound at, used to name the
     * environment variables.
     *
     * FIFO support is part of the platform (minSdk 26), so a failure here is a real
     * error — a full disk, permissions, a taken path — not a missing feature: this
     * throws [IOException] with the cause, and the caller ends the run with that
     * failure instead of running the script without a channel. A partially created
     * directory is removed before the throw.
     */
    fun create(dataDir: File, guestDataDir: String): PluginHostFifos {
        val dir = try {
            Files.createTempDirectory(dataDir.toPath(), ".host-").toFile()
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("cannot create the plugin host channel directory", e)
        }
        try {
            val request = File(dir, REQUEST_FIFO)
            val response = File(dir, RESPONSE_FIFO)
            Os.mkfifo(request.path, FIFO_MODE)
            Os.mkfifo(response.path, FIFO_MODE)
            // No O_CLOEXEC: it needs API 27 and fcntlInt API 30 while minSdk is 26.
            // Not needed for isolation either — both ways the app spawns children
            // close every descriptor past stdio before exec: pty.c's child loop and
            // ProcessBuilder's forkAndExec alike, so the spawned engine never sees
            // these two fds.
            val requestFd = Os.open(request.path, OPEN_FLAGS, 0)
            val responseFd = try {
                Os.open(response.path, OPEN_FLAGS, 0)
            } catch (e: Exception) {
                closeFdQuietly(requestFd)
                throw e
            }
            return PluginHostFifos(
                directory = dir,
                guestDirectory = "${guestDataDir.trimEnd('/')}/${dir.name}",
                transport = FifoTransport(requestFd, responseFd),
            )
        } catch (e: IOException) {
            dir.deleteRecursively()
            throw e
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw IOException("cannot create the plugin host channel", e)
        }
    }
}

/**
 * close(2) while tearing down or unwinding a partial create. The fd belongs to a
 * run that is ending either way; the only realistic failure is EBADF on a double
 * close, and even a leaked fd dies with the process — nothing worth reporting.
 */
private fun closeFdQuietly(fd: FileDescriptor) {
    try {
        Os.close(fd)
    } catch (e: ErrnoException) {
        // ignored on purpose
    }
}

/**
 * One run's FIFO channel endpoints: [directory] on the host, [guestDirectory] the
 * path the environment sees it at, [transport] serving the channel, and [env] the
 * `ZT_HOST_*` pairs the script launch adds. [close] shuts the transport and removes
 * the directory — called when the run ends.
 */
internal class PluginHostFifos(
    val directory: File,
    val guestDirectory: String,
    val transport: HostTransport,
) : Closeable {

    /** The guest path of the request FIFO. */
    val requestPath: String get() = "$guestDirectory/${PluginHostFifo.REQUEST_FIFO}"

    /** The guest path of the response FIFO. */
    val responsePath: String get() = "$guestDirectory/${PluginHostFifo.RESPONSE_FIFO}"

    /** The environment pairs the launch spec gains so scripts can find the FIFOs. */
    val env: Map<String, String>
        get() = mapOf("ZT_HOST_REQ" to requestPath, "ZT_HOST_RES" to responsePath)

    override fun close() {
        try {
            transport.close()
        } catch (e: IOException) {
            // Teardown: the transport is already dead or its guest is gone; a
            // failed close changes nothing the run can still observe. The
            // directory still gets removed.
        }
        directory.deleteRecursively()
    }
}

/**
 * Reads and writes the two FIFO ends. Both file descriptors stay `O_NONBLOCK`, so
 * every syscall either completes or reports EAGAIN; [poll] waits with a timeout
 * between attempts, which is also how [close] is noticed — no wakeup pipe needed
 * at channel scale.
 */
private class FifoTransport(
    private val requestFd: FileDescriptor,
    private val responseFd: FileDescriptor,
) : HostTransport {

    private val closed = AtomicBoolean(false)
    private val readBuffer = ByteArray(PluginHostFifo.READ_CHUNK)
    private var readPos = 0
    private var readLen = 0

    override fun readLine(maxBytes: Int): HostLine? {
        val line = ByteArrayOutputStream()
        var overflowed = false
        while (true) {
            val b = nextByte() ?: return when {
                line.size() == 0 -> null
                // End of stream mid-line still delivers what arrived; a channel
                // transport never sees this (O_RDWR), but tests and future
                // transports may.
                else -> HostLine(line.toString("UTF-8"), overflowed)
            }
            if (b == '\n'.code) return HostLine(line.toString("UTF-8"), overflowed)
            if (line.size() < maxBytes) line.write(b) else overflowed = true
        }
    }

    /** The next request byte, or null once closed. Blocks in poll between reads. */
    private fun nextByte(): Int? {
        while (true) {
            if (closed.get()) return null
            if (readPos < readLen) return readBuffer[readPos++].toInt() and 0xFF
            pollFd(requestFd, OsConstants.POLLIN, PluginHostFifo.POLL_MS)
            try {
                val n = Os.read(requestFd, readBuffer, 0, readBuffer.size)
                if (n > 0) {
                    readPos = 0
                    readLen = n
                }
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN) throw IOException(Os.strerror(e.errno), e)
            }
        }
    }

    override fun writeLine(line: String) {
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        var offset = 0
        while (offset < bytes.size) {
            if (closed.get()) throw IOException("host channel closed")
            pollFd(responseFd, OsConstants.POLLOUT, PluginHostFifo.POLL_MS)
            try {
                offset += Os.write(responseFd, bytes, offset, bytes.size - offset)
            } catch (e: ErrnoException) {
                when (e.errno) {
                    OsConstants.EAGAIN -> Unit
                    OsConstants.EPIPE, OsConstants.EBADF ->
                        throw IOException("host channel guest is gone", e)
                    else -> throw IOException(Os.strerror(e.errno), e)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeFdQuietly(requestFd)
        closeFdQuietly(responseFd)
    }

    /** Polls [fd] for [events]; a timeout just means "check the closed flag again". */
    private fun pollFd(fd: FileDescriptor, events: Int, timeoutMs: Int) {
        val fds = arrayOf(
            StructPollfd().apply {
                this.fd = fd
                this.events = events.toShort()
            },
        )
        try {
            Os.poll(fds, timeoutMs)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EINTR) throw IOException(Os.strerror(e.errno), e)
        }
    }
}
