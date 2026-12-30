package outing

import com.sun.net.httpserver.HttpServer

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import scala.util.Try

/** Discord の API と Gateway の、使う所だけの模擬サーバーです。テストが、Gateway の側を 1 手ずつ動かします。 */
final class FakeDiscord extends AutoCloseable {
  val posted = LinkedBlockingQueue[ujson.Value]()
  val failures = ConcurrentLinkedQueue[(Int, String)]()
  private val connections = LinkedBlockingQueue[Gateway]()
  private val sockets =
    ServerSocket(0, 50, InetAddress.getLoopbackAddress)
  private val server =
    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)

  val gateway: String = s"ws://127.0.0.1:${sockets.getLocalPort}"

  Thread.ofVirtual.start(() => {
    while (!sockets.isClosed)
      Try(sockets.accept()).foreach(socket => connections.put(Gateway(socket)))
  }): Unit
  server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())
  server.createContext(
    "/",
    exchange => {
      val body = String(exchange.getRequestBody.readAllBytes, "UTF-8")
      val (status, reply) =
        if (exchange.getRequestHeaders.getFirst("Authorization") != "Bot token")
          401 -> "{}"
        else if (exchange.getRequestURI.getPath == "/gateway/bot")
          200 -> s"""{"url":"$gateway"}"""
        else
          Option(failures.poll()).getOrElse({
            val message = ujson.read(body)
            message("path") = exchange.getRequestURI.getPath
            posted.put(message)
            200 -> "{}"
          })
      val bytes = reply.getBytes("UTF-8")
      exchange.sendResponseHeaders(status, bytes.length)
      exchange.getResponseBody.write(bytes)
      exchange.close()
    }
  ): Unit
  server.start()

  def client(all: Boolean = false, token: String = "token"): Discord =
    Discord(token, all, s"http://127.0.0.1:${server.getAddress.getPort}")

  /** 次につながった、Gateway の 1 本の接続です。 */
  def accept(): Gateway =
    Option(connections.poll(30, TimeUnit.SECONDS))
      .getOrElse(sys.error("not connected"))

  override def close(): Unit = {
    sockets.close()
    server.stop(0)
  }
}

/** RFC 6455 の、サーバーの側の最小の実装です。 */
final class Gateway(socket: Socket) {
  private val in = DataInputStream(socket.getInputStream)
  private val head =
    Iterator
      .continually(in.read().toChar)
      .scanLeft("")(_ + _)
      .find(_.endsWith("\r\n\r\n"))
      .getOrElse("")

  /** 接続した URL の経路です。 */
  val path: String = head.split(" ")(1)

  private val accepted =
    Base64.getEncoder.encodeToString(
      MessageDigest
        .getInstance("SHA-1")
        .digest(
          (head.linesIterator
            .find(_.toLowerCase.startsWith("sec-websocket-key:"))
            .fold("")(_.split(": ")(1).trim) +
            "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes
        )
    )
  socket.getOutputStream.write(
    s"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accepted\r\n\r\n".getBytes
  )

  def send(op: Int, data: ujson.Value, sequence: Option[Int] = None, name: String = ""): Unit = {
    val text =
      ujson.write(
        ujson.Obj(
          "op" -> op,
          "d" -> data,
          "s" -> sequence.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
          "t" -> (if (name.isEmpty) ujson.Null else ujson.Str(name))
        )
      )
    frame(1, text.getBytes("UTF-8"))
  }

  def close(code: Int): Unit = {
    frame(8, ByteBuffer.allocate(2).putShort(code.toShort).array)
    socket.close()
  }

  /** 次に届いた、ハートビート以外のメッセージです。 */
  def next(): ujson.Value =
    read() match {
      case beat if beat("op").num == 1 => next()
      case other                       => other
    }

  def read(): ujson.Value = {
    val first = in.readUnsignedByte()
    val size =
      in.readUnsignedByte() & 0x7f match {
        case 126   => in.readUnsignedShort()
        case small => small
      }
    val mask = in.readNBytes(4)
    val bytes =
      in.readNBytes(size).zipWithIndex.map((byte, at) => (byte ^ mask(at % 4)).toByte)
    if ((first & 0x0f) == 1) ujson.read(String(bytes, "UTF-8"))
    else ujson.Obj("op" -> -1, "code" -> ByteBuffer.wrap(bytes).getShort.toInt)
  }

  private def frame(kind: Int, bytes: Array[Byte]): Unit = {
    val size =
      if (bytes.length < 126) Array(bytes.length.toByte)
      else
        Array(126.toByte, (bytes.length >> 8).toByte, bytes.length.toByte)
    socket.getOutputStream.write(((0x80 | kind).toByte +: size) ++ bytes)
    socket.getOutputStream.flush()
  }
}
