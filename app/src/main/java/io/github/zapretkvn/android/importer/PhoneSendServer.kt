package io.github.zapretkvn.android.importer

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * «С телефона» (owner 2026-12-18: «QR/код для получения подписки на Android TV как в хаппе»): a TV has no keyboard worth typing a
 * subscription link on. The TV opens a tiny page on the home network for a few minutes; its address with a one-time secret is shown as
 * a QR code; the phone scans it, the browser opens the page, the person pastes the link and presses «Отправить», and the TV imports it
 * as if it had been scanned. Only devices of the local network are answered, only with the secret, only one text is taken, and the
 * page closes itself after [LIFETIME_MS] or when the dialog closes.
 */
class PhoneSendServer(
    private val onText: (String) -> Unit,
    private val random: SecureRandom = SecureRandom(),
) {
    @Volatile private var socket: ServerSocket? = null
    @Volatile var url: String = ""
        private set
    @Volatile var received: Boolean = false
        private set
    val token: String = newToken(random)

    /** Starts on the first private IPv4 address of a network interface; returns the page address, or null when the device has none. */
    fun start(address: InetAddress? = localAddress()): String? {
        val host = address ?: return null
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(host, 0), 8) }
        socket = server
        url = "http://${host.hostAddress}:${server.localPort}/t/$token"
        val startedAt = System.currentTimeMillis()
        thread(name = "phone-send", isDaemon = true) {
            while (!server.isClosed) {
                if (System.currentTimeMillis() - startedAt > LIFETIME_MS) { stop(); break }
                val client = try { server.soTimeout = 1000; server.accept() } catch (_: java.net.SocketTimeoutException) { continue } catch (_: SocketException) { break }
                thread(name = "phone-send-client", isDaemon = true) { client.use { serve(it) } }
            }
        }
        return url
    }

    fun stop() { runCatching { socket?.close() }; socket = null }

    private fun serve(client: Socket) {
        client.soTimeout = 10_000
        val reply = try {
            if (!isLocalPeer(client.inetAddress)) Reply(403, "Только из домашней сети") else {
                val request = readRequest(BufferedInputStream(client.getInputStream()))
                handle(request)
            }
        } catch (_: Exception) { Reply(400, "Неверный запрос") }
        val body = reply.html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 ${reply.status} ${if (reply.status == 200) "OK" else "Error"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        runCatching { client.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(body); flush() } }
    }

    internal fun handle(request: Request): Reply {
        if (request.path != "/t/$token") return Reply(404, page("Страница не найдена", "<p>Отсканируйте QR-код на экране ещё раз.</p>"))
        if (received) return Reply(200, page("Уже отправлено", "<p>Телевизор уже получил ссылку. Чтобы отправить ещё одну, откройте «С телефона» на нём снова.</p>"))
        return when (request.method) {
            "GET" -> Reply(200, FORM)
            "POST" -> {
                val text = formField(request.body, "text")?.trim().orEmpty()
                if (text.isEmpty()) Reply(200, FORM) else {
                    received = true
                    onText(text)
                    Reply(200, page("Отправлено", "<p>Готово: ссылка на экране телевизора. Эту страницу можно закрыть.</p>"))
                }
            }
            else -> Reply(405, page("Неверный запрос", ""))
        }
    }

    data class Request(val method: String, val path: String, val body: String)
    data class Reply(val status: Int, val html: String)

    companion object {
        const val LIFETIME_MS = 10 * 60 * 1000L
        const val MAX_BODY = 64 * 1024
        private const val ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789"

        fun newToken(random: SecureRandom): String = (1..20).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

        /** The first site-local IPv4 of an interface that is up (Wi-Fi or Ethernet of a TV box); never the VPN's own tun. */
        fun localAddress(): InetAddress? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.name.startsWith("tun") }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }.getOrNull()

        /** Private IPv4 (10/8, 172.16/12, 192.168/16), link-local and loopback: the home network only. */
        fun isLocalPeer(address: InetAddress?): Boolean = address != null && (address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress)

        fun readRequest(input: InputStream): Request {
            val head = ByteArrayOutputStream(); var last4 = 0
            while (true) {
                val b = input.read(); if (b < 0) break
                head.write(b); last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) break
                require(head.size() <= 16 * 1024) { "head too long" }
            }
            val lines = head.toString(Charsets.US_ASCII.name()).split("\r\n")
            val parts = lines.first().split(" ")
            require(parts.size >= 2)
            val length = lines.drop(1).firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            require(length in 0..MAX_BODY)
            val body = ByteArray(length); var read = 0
            while (read < length) { val n = input.read(body, read, length - read); if (n < 0) break; read += n }
            return Request(parts[0], parts[1].substringBefore('?'), String(body, 0, read, Charsets.UTF_8))
        }

        fun formField(body: String, name: String): String? = body.split('&').map { it.split('=', limit = 2) }
            .firstOrNull { it[0] == name }?.getOrNull(1)?.let { URLDecoder.decode(it, "UTF-8") }

        private fun page(title: String, inner: String) = """<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Zapret KVN</title>
<style>body{font-family:system-ui,sans-serif;margin:0;padding:24px;background:#f4f6fb;color:#1b1c20}h1{font-size:22px}textarea{width:100%;box-sizing:border-box;min-height:140px;font-size:16px;padding:12px;border-radius:12px;border:1px solid #c5c8d4}button{margin-top:14px;width:100%;padding:14px;font-size:17px;border:0;border-radius:24px;background:#3157d5;color:#fff}p{line-height:1.45}</style></head>
<body><h1>$title</h1>$inner</body></html>"""

        private val FORM = page(
            "Отправить на телевизор",
            """<p>Вставьте ссылку подписки или ключ сервера (vless://, hysteria2://, ss:// и другие) и нажмите «Отправить». Они появятся в Zapret KVN на телевизоре.</p>
<form method="post"><textarea name="text" autofocus placeholder="https://… или vless://…"></textarea><button type="submit">Отправить</button></form>""",
        )
    }
}
