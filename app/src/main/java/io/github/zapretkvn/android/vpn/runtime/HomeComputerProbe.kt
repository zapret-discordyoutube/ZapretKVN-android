package io.github.zapretkvn.android.vpn.runtime

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Does the home computer carry traffic again? Asked before the phone goes back to it (owner 2026-12-18 «Слишком часто
 * переключается теперь»). A plain TCP connect proved nothing: the app's own socket entered the phone's VPN, whose TUN stack
 * accepts every TCP connect by itself, so a computer that was switched off «answered» once a minute, the phone went back,
 * waited ~19 s on it and fell back again.
 *
 * Now the socket is protected from the phone's own tunnel by the VPN service ([outsideVpnSocket]; binding it to the Wi-Fi
 * `Network` instead is refused with EPERM for an app inside its own VPN, proven on the emulator), logs in to the computer's SOCKS5
 * port with the phone's own login and fetches `generate_204` through it: «yes» only when the computer's VPN really took a
 * request to the internet and back. One small request (~300 bytes) at most once a minute while the screen is on.
 */
internal object HomeComputerProbe {
    const val HOST = "connectivitycheck.gstatic.com"
    private const val TIMEOUT_MILLIS = 4_000

    /** A socket that bypasses the phone's own VPN (the running service protects it); throws when the service refuses. */
    fun outsideVpnSocket(): Socket = Socket().also { s ->
        s.bind(null)
        if (!io.github.zapretkvn.android.network.BrowserTransport.SocketGuard.protect(s)) { s.close(); throw java.io.IOException("VpnService.protect refused") }
    }

    fun carries(socket: Socket, address: String, port: Int, username: String, password: String): Boolean =
        failure(socket, address, port, username, password) == null

    /** Null when the computer carried the request, otherwise the step that failed (for the runtime log). */
    fun failure(socket: Socket, address: String, port: Int, username: String, password: String): String? = try {
        socket.use { s ->
            s.soTimeout = TIMEOUT_MILLIS
            s.connect(InetSocketAddress(address, port), TIMEOUT_MILLIS)
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(byteArrayOf(5, 1, 2)); out.flush()   // SOCKS5, one method: username/password (the computer requires a login)
            input.readExactly(2).let { if (!it.contentEquals(byteArrayOf(5, 2))) return "метод ${it.joinToString()}" }
            val user = username.toByteArray(); val pass = password.toByteArray()
            if (user.isEmpty() || user.size > 255 || pass.size > 255) return "логин"
            out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass); out.flush()
            if (input.readExactly(2)[1].toInt() != 0) return "логин отклонён"
            val host = HOST.toByteArray()
            out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(0, 80)); out.flush()
            val head = input.readExactly(4)
            if (head[0].toInt() != 5 || head[1].toInt() != 0) return "CONNECT ответ ${head[1]}"
            when (head[3].toInt()) {
                1 -> input.readExactly(4 + 2)
                4 -> input.readExactly(16 + 2)
                3 -> input.readExactly((input.read() and 0xFF) + 2)
                else -> return "адрес ${head[3]}"
            }
            out.write("GET /generate_204 HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
            val status = buildString {
                while (length < 64) { val c = input.read(); if (c < 0 || c == '\n'.code) break; append(c.toChar()) }
            }
            if (status.startsWith("HTTP/1.") && status.split(' ').getOrNull(1) == "204") null else "ответ «${status.trim().take(40)}»"
        }
    } catch (error: Exception) {
        error.javaClass.simpleName + (error.message?.let { ": " + it.take(80) } ?: "")
    }

    private fun InputStream.readExactly(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = read(buffer, read, count - read)
            if (n < 0) throw java.io.EOFException()
            read += n
        }
        return buffer
    }
}
