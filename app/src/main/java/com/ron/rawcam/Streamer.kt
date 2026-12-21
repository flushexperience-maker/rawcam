package com.ron.rawcam

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

// MJPEG over HTTP on localhost only; reach it from the PC with adb forward
class Streamer(private val port: Int) {
    @Volatile var frame: ByteArray? = null
    @Volatile var hasClient = false
    private var server: ServerSocket? = null

    fun start() {
        thread {
            runCatching {
                val s = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                server = s
                while (!s.isClosed) serve(s.accept())   // one viewer at a time
            }
        }
    }

    private fun serve(socket: Socket) {
        runCatching {
            socket.use {
                val out = it.getOutputStream()
                out.write(("HTTP/1.0 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=f\r\n\r\n").toByteArray())
                hasClient = true
                var last: ByteArray? = null
                while (server?.isClosed == false) {
                    val f = frame
                    if (f == null || f === last) { Thread.sleep(10); continue }
                    last = f
                    out.write(("--f\r\nContent-Type: image/jpeg\r\n" +
                        "Content-Length: ${f.size}\r\n\r\n").toByteArray())
                    out.write(f)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
            }
        }
        hasClient = false
    }

    fun stop() { runCatching { server?.close() } }
}
