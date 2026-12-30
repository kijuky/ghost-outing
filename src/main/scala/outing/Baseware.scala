package outing

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

/** ベースウェアの代わりに SSTP を受ける、模擬サーバーです。台詞を `show` に渡します。
  *
  * Ourin と同じく、Charset か Sender の無いリクエストは 400、居ないゴースト宛ては 404 にします。
  *
  * @param ghost 住んでいるゴーストの名前です
  * @param reply 話しかけられたときの返事のスクリプトです。`None` なら、返事を返さないベースウェアになります
  */
final class Baseware private (
    server: ServerSocket,
    ghost: String,
    reply: String => Option[String],
    show: String => Unit
) extends AutoCloseable {
  private val received = CopyOnWriteArrayList[String]()

  val port: Int = server.getLocalPort

  /** これまでに届いたリクエストです。 */
  def requests: Seq[String] = received.asScala.toSeq

  override def close(): Unit = server.close()

  private def serve(): Unit = {
    while (!server.isClosed) {
      Try(server.accept()).foreach(Using.resource(_)(handle))
    }
  }

  private def handle(socket: Socket): Unit = {
    val text = readHead(socket)
    received.add(text)
    val response = respond(text)
    socket.getOutputStream.write(response.getBytes(StandardCharsets.UTF_8))
  }

  private def readHead(socket: Socket): String = {
    val bytes =
      Iterator
        .continually(socket.getInputStream.read())
        .takeWhile(_ >= 0)
        .scanLeft(Vector.empty[Byte])((read, next) => read :+ next.toByte)
        .find(_.endsWith("\r\n\r\n".getBytes))
        .getOrElse(Vector.empty)
    String(bytes.toArray, StandardCharsets.UTF_8)
  }

  private def respond(text: String): String = {
    val lines = text.split("\r\n").toSeq
    val headers =
      lines.drop(1).map(_.split(": ", 2)).collect {
        case Array(name, value) => name -> value
      }.toMap
    val method = lines.headOption.fold("")(_.takeWhile(_ != ' '))
    if (!headers.contains("Charset") || !headers.contains("Sender"))
      Baseware.response("400 Bad Request")
    else if (headers.get("ReceiverGhostName").exists(_ != ghost))
      Baseware.response("404 Not Found")
    else accept(method, headers)
  }

  private def accept(method: String, headers: Map[String, String]): String =
    method match {
      case "SEND" =>
        show(readable(headers.getOrElse("Script", "")))
        Baseware.response("200 OK")
      case "COMMUNICATE" =>
        val sentence = headers.getOrElse("Sentence", "")
        show(s"（${headers("Sender")} → $ghost）$sentence")
        reply(sentence) match {
          case Some(script) =>
            show(s"【$ghost】${readable(script)}")
            Baseware.response("200 OK", s"Script: $script\r\n")
          case None => Baseware.response("204 No Content")
        }
      case "EXECUTE" if headers.get("Command").contains("GetName") =>
        Baseware.response("200 OK", s"\r\n$ghost,\r\n")
      case _ => Baseware.response("501 Not Implemented")
    }

  private def readable(script: String): String =
    SakuraScript.words(script)
}

object Baseware {
  private def response(status: String, rest: String = ""): String =
    s"SSTP/1.4 $status\r\nCharset: UTF-8\r\n$rest\r\n"

  def start(
      port: Int,
      ghost: String,
      reply: String => Option[String],
      show: String => Unit
  ): Baseware = {
    val server = ServerSocket(port, 50, InetAddress.getLoopbackAddress)
    val baseware = Baseware(server, ghost, reply, show)
    Thread.ofVirtual.start(() => baseware.serve())
    baseware
  }

  /** 模擬サーバーに住む、灯りの好きなゴースト「カンテラ」の返事です。 */
  def lantern(sentence: String): Option[String] =
    Some(
      if (sentence.startsWith("また"))
        """\0\s[0]おや、覚えていてくれたんだ。\w5今夜は、新しい灯心の話をしようか。\e"""
      else
        """\0\s[0]ここは夜の長い所だよ。\w5だから、灯りの話ならいくらでもできるんだ。\e"""
    )

  /** 家で留守番をするゴースト「ツムギ」の返事です。 */
  val keeper: String => Option[String] =
    _ => Some("""\0\s[0]おかえり。\e""")
}
