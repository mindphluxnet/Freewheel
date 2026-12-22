package org.freewheel.transfer

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A small HTTP server in the local network that takes GPX files from a computer:
 * open `http://<phone>:8765/<token>` in a browser and drop the files there, or
 * `curl -T route.gpx http://<phone>:8765/<token>/`.
 *
 * It runs only while the user has switched it on and stops itself after
 * [IDLE_TIMEOUT_MS] without uploads. Every request needs the secret [token]
 * as first path segment; after [MAX_BAD_REQUESTS] requests with a wrong one it stops.
 *
 * [onFile] gets the file name and content and returns the text shown in the
 * browser; it throws to reject the file (its message is shown instead).
 */
class GpxReceiver(
    private val token: String,
    private val onFile: (name: String, bytes: ByteArray) -> String,
    private val onStopped: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connections = Semaphore(4)
    private val stopped = AtomicBoolean(false)
    private val badRequests = AtomicInteger()
    private var server: ServerSocket? = null
    @Volatile private var lastActivity = 0L

    /** Starts listening on [PORT] (or any free port if it is taken); returns the port. */
    fun start(): Int {
        val s = ServerSocket().apply { reuseAddress = true }
        try {
            s.bind(InetSocketAddress(PORT))
        } catch (_: IOException) {
            s.bind(InetSocketAddress(0))
        }
        server = s
        lastActivity = SystemClock.elapsedRealtime()
        scope.launch { acceptLoop(s) }
        scope.launch {
            while (isActive) {
                delay(10_000)
                if (SystemClock.elapsedRealtime() - lastActivity > IDLE_TIMEOUT_MS) stop()
            }
        }
        Log.i(TAG, "listening on port ${s.localPort}")
        return s.localPort
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        try { server?.close() } catch (_: IOException) {}
        scope.cancel()
        Log.i(TAG, "stopped")
        onStopped()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!stopped.get()) {
            val c = try {
                s.accept()
            } catch (_: SocketException) {
                break // closed by stop()
            }
            scope.launch { connections.withPermit { c.use { handle(it) } } }
        }
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 15_000
            val input = c.getInputStream().buffered()
            val out = c.getOutputStream()
            val (method, target) = readLine(input)?.split(' ')?.takeIf { it.size == 3 }?.let { it[0] to it[1] } ?: return
            val headers = readHeaders(input) ?: return respond(out, 431, "Request header too large")
            val segments = target.substringBefore('?').trim('/').split('/')

            if (!validToken(segments[0])) {
                respond(out, 404, "Not found")
                if (target != "/favicon.ico" && badRequests.incrementAndGet() > MAX_BAD_REQUESTS) stop()
                return
            }
            lastActivity = SystemClock.elapsedRealtime()
            when {
                (method == "GET" || method == "HEAD") && segments.size == 1 ->
                    respond(out, 200, PAGE, "text/html; charset=utf-8", body = method == "GET")
                method == "PUT" && segments.size <= 2 -> {
                    val length = headers["content-length"]?.toLongOrNull()
                        ?: return respond(out, 411, "Content-Length required")
                    if (length > MAX_FILE_BYTES) return respond(out, 413, "File too large")
                    if (headers["expect"].equals("100-continue", ignoreCase = true)) {
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
                    }
                    val bytes = readBody(input, length.toInt()) ?: return
                    val name = segments.getOrNull(1)?.let { Uri.decode(it) }?.substringAfterLast('/').orEmpty()
                    val (status, text) = try {
                        200 to onFile(name, bytes)
                    } catch (e: Exception) {
                        422 to (e.message ?: e.javaClass.simpleName)
                    }
                    lastActivity = SystemClock.elapsedRealtime()
                    respond(out, status, text)
                }
                else -> respond(out, 405, "Method not allowed")
            }
        } catch (e: IOException) {
            Log.w(TAG, "connection: ${e.message}")
        }
    }

    private fun validToken(candidate: String) =
        MessageDigest.isEqual(candidate.toByteArray(), token.toByteArray())

    private fun respond(out: OutputStream, status: Int, text: String, type: String = "text/plain; charset=utf-8", body: Boolean = true) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${REASONS[status] ?: "Error"}\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (body) out.write(bytes)
        out.flush()
    }

    /** Header names in lower case; null if there are too many or they are too long. */
    private fun readHeaders(input: InputStream): Map<String, String>? {
        val headers = mutableMapOf<String, String>()
        repeat(64) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) return headers
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        return null
    }

    /** One CRLF-terminated line (max 8 KiB), or null at end of stream or when too long. */
    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) break
            if (buf.size() >= 8192) return null
            buf.write(b)
        }
        return buf.toString(Charsets.ISO_8859_1.name()).trimEnd('\r')
    }

    private fun readBody(input: InputStream, length: Int): ByteArray? {
        val bytes = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(bytes, off, length - off)
            if (n == -1) return null
            off += n
        }
        return bytes
    }

    companion object {
        private const val TAG = "GpxReceiver"
        const val PORT = 8765
        const val IDLE_TIMEOUT_MS = 10 * 60_000L
        private const val MAX_FILE_BYTES = 20L * 1024 * 1024
        private const val MAX_BAD_REQUESTS = 30
        private val REASONS = mapOf(
            200 to "OK", 404 to "Not Found", 405 to "Method Not Allowed", 411 to "Length Required",
            413 to "Payload Too Large", 422 to "Unprocessable Content", 431 to "Request Header Fields Too Large",
        )

        private const val TOKEN_CHARS = "abcdefghjkmnpqrstuvwxyz23456789"

        /** A random token for the URL; letters and digits that are easy to tell apart. */
        fun newToken(length: Int = 6): String {
            val rnd = SecureRandom()
            return String(CharArray(length) { TOKEN_CHARS[rnd.nextInt(TOKEN_CHARS.length)] })
        }

        /** The phone's IPv4 address in the local network (Wi-Fi preferred), or null without one. */
        fun localAddress(): String? {
            val candidates = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { nif.name to it } }
                .filter { (_, a) -> a.isSiteLocalAddress }
            return (candidates.firstOrNull { (name, _) -> name.startsWith("wlan") } ?: candidates.firstOrNull())
                ?.second?.hostAddress
        }

        private val PAGE = """
            <!DOCTYPE html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Freewheel</title>
            <style>
              :root { color-scheme: light dark; font-family: system-ui, sans-serif; }
              body { max-width: 40rem; margin: 3rem auto; padding: 0 1rem; }
              #drop { display: block; border: 2px dashed #888; border-radius: 12px; padding: 3rem 1rem;
                      text-align: center; cursor: pointer; }
              #drop.over { border-color: #2a7; background: rgba(34,170,119,.1); }
              ul { list-style: none; padding: 0; } li { padding: .4rem 0; }
              .ok { color: #2a7; } .err { color: #d33; }
            </style></head>
            <body>
            <h1>Freewheel</h1>
            <label id="drop"><input type="file" id="pick" accept=".gpx,application/gpx+xml" multiple hidden><span id="hint"></span></label>
            <ul id="log"></ul>
            <script>
            const T = navigator.language.startsWith('de')
              ? { hint: 'GPX-Dateien hierher ziehen oder klicken', sending: 'wird gesendet …', offline: 'Handy nicht erreichbar – ist der Empfang in der App noch an?' }
              : { hint: 'Drop GPX files here or click', sending: 'sending …', offline: 'Phone not reachable – is receiving still on in the app?' };
            const drop = document.getElementById('drop'), pick = document.getElementById('pick'), log = document.getElementById('log');
            document.getElementById('hint').textContent = T.hint;
            const base = location.pathname.replace(/\/$/, '');
            async function send(files) {
              for (const f of files) {
                const li = document.createElement('li');
                li.textContent = f.name + ': ' + T.sending;
                log.prepend(li);
                try {
                  const r = await fetch(base + '/' + encodeURIComponent(f.name), { method: 'PUT', body: f });
                  li.textContent = f.name + ': ' + await r.text();
                  li.className = r.ok ? 'ok' : 'err';
                } catch (e) {
                  li.textContent = f.name + ': ' + T.offline;
                  li.className = 'err';
                }
              }
            }
            addEventListener('dragover', e => { e.preventDefault(); drop.classList.add('over'); });
            addEventListener('dragleave', e => { if (!e.relatedTarget) drop.classList.remove('over'); });
            addEventListener('drop', e => { e.preventDefault(); drop.classList.remove('over'); send([...e.dataTransfer.files]); });
            pick.addEventListener('change', () => { const fs = [...pick.files]; pick.value = ''; send(fs); });
            </script>
            </body></html>
        """.trimIndent()
    }
}
