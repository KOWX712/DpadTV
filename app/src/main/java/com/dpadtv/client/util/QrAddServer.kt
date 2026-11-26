package com.dpadtv.client.util

import android.content.Context
import android.net.ConnectivityManager
import com.dpadtv.client.R
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * 极小的局域网接收服务：给电视端「扫码添加片源」用。
 *
 * · 手机扫码打开网页 → 在手机上选文件（FileReader 读成文本），或直接粘贴 → 提交
 * · 服务端只接收纯文本，不解 multipart，逻辑简单可靠
 * · IP 优先取 ConnectivityManager 的「当前活动网络」，避免多网卡（VPN / 热点 / 虚拟网卡）选错网段
 */
class QrAddServer(
    private val context: Context,
    private val port: Int = 8765,
    /** 收到 JSON / M3U 文本，返回成功导入的条数；抛异常表示解析失败 */
    private val onImport: (String) -> Int,
) {
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    val url: String get() = "http://${localIp()}:$port"

    /** 当前活动网络的 IPv4 地址；取不到时退回遍历网卡，再退回 127.0.0.1 */
    fun localIp(): String {
        // ① 首选：系统认为当前正在用的网络（Wi-Fi 或以太网）
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork
            if (network != null) {
                val lp = cm.getLinkProperties(network)
                val ip = lp?.linkAddresses
                    ?.map { it.address }
                    ?.filterIsInstance<Inet4Address>()
                    ?.firstOrNull { !it.isLoopbackAddress }
                if (ip != null) return ip.hostAddress ?: "127.0.0.1"
            }
        }
        // ② 退回：遍历网卡，跳过常见虚拟/隧道网卡，优先私网段
        runCatching {
            val candidates = NetworkInterface.getNetworkInterfaces().asSequence().toList()
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .filterNot { n ->
                    val name = n.name.lowercase()
                    name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") ||
                            name.startsWith("rmnet") || name.contains("vpn") || name.startsWith("dummy")
                }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }.toList()
            val preferred = candidates.firstOrNull { it.startsWith("192.168.") }
                ?: candidates.firstOrNull { it.startsWith("10.") }
                ?: candidates.firstOrNull { ip ->
                    val p = ip.split('.')
                    p.size == 4 && p[0] == "172" && (p[1].toIntOrNull() ?: 0) in 16..31
                }
                ?: candidates.firstOrNull()
            if (preferred != null) return preferred
        }
        return "127.0.0.1"
    }

    fun start(): Boolean {
        return running || try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            running = true
            thread(isDaemon = true) { acceptLoop() }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop() {
        while (running) {
            val client = try {
                serverSocket?.accept() ?: break
            } catch (_: Exception) {
                break
            }
            thread(isDaemon = true) { runCatching { handle(client) } }
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(' ').getOrNull(1) ?: "/"
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val out = socket.getOutputStream()
            when {
                path.startsWith("/save") -> {
                    if (contentLength <= 0 || contentLength > 2 * 1024 * 1024) {
                        respond(out, context.getString(R.string.qr_empty_or_large))
                        return
                    }
                    val body = readBody(reader, contentLength)
                    val raw = body.substringAfter("text=", body)
                    val text = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                    val count = try {
                        onImport(text)
                    } catch (_: Exception) {
                        -1
                    }
                    respond(
                        out,
                        if (count >= 0) {
                            context.getString(R.string.qr_imported, count)
                        } else {
                            context.getString(R.string.qr_parse_failed)
                        },
                    )
                }

                else -> respondHtml(out, page())
            }
        }
    }

    private fun readBody(reader: BufferedReader, length: Int): String {
        val buf = CharArray(length)
        var read = 0
        while (read < length) {
            val n = reader.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, 0, read)
    }

    private fun respond(out: OutputStream, message: String) {
        respondHtml(
            out, fillHtml(
                "qr_result.html",
                "message" to message,
                "back_link" to context.getString(R.string.qr_back_link),
            )
        )
    }

    /** HTML 模板放在 assets 里，全部文案来自 strings.xml，只把标记留在模板中 */
    private fun assetText(name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    private fun fillHtml(asset: String, vararg values: Pair<String, String>): String {
        var html = assetText(asset)
        values.forEach { (key, value) -> html = html.replace("{{$key}}", value) }
        return html
    }

    private fun respondHtml(out: OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun page(): String = fillHtml(
        "qr_add.html",
        "page_title" to context.getString(R.string.qr_page_title),
        "intro_prefix" to context.getString(R.string.qr_intro_prefix),
        "intro_pick_file" to context.getString(R.string.qr_intro_pick_file),
        "intro_middle" to context.getString(R.string.qr_intro_middle),
        "intro_paste_text" to context.getString(R.string.qr_intro_paste_text),
        "intro_suffix" to context.getString(R.string.qr_intro_suffix),
        "choose_file" to context.getString(R.string.qr_choose_file),
        "submit" to context.getString(R.string.qr_submit),
        "footer" to context.getString(R.string.qr_footer),
        "file_read_prefix" to context.getString(R.string.qr_file_read_prefix),
        "file_read_suffix" to context.getString(R.string.qr_file_read_suffix),
        "read_failed" to context.getString(R.string.qr_read_failed),
    )
}
