package outing

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/** Zulip の API の、使う所だけの模擬サーバーです。ユーザー 1 が自分（ソラマメ）、2 と 3 が人、9 がほかのボットです。 */
final class FakeZulip extends AutoCloseable {
  final case class Posted(to: String, topic: String, content: String)

  val posted = LinkedBlockingQueue[Posted]()
  val registered = AtomicInteger()

  /** 次の、その経路へのリクエストに返す失敗です。 */
  val failures = ConcurrentLinkedQueue[(String, Int, String)]()
  private val events = LinkedBlockingQueue[ujson.Value]()
  private val eventId = AtomicInteger()

  private val server =
    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
  server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())
  server.createContext("/api/v1/", handle(_))
  server.start()

  val site: String = s"http://127.0.0.1:${server.getAddress.getPort}/"

  def client(key: String = "key"): Zulip = Zulip(site, "sora-bot@example.com", key)

  override def close(): Unit = server.stop(0)

  /** チャンネル 5 の「雑談」での発言です。 */
  def say(
      content: String,
      sender: Int = 2,
      flags: Seq[String] = Seq("mentioned"),
      topic: String = "雑談"
  ): Unit =
    event(
      sender,
      flags,
      content,
      ujson.Obj(
        "type" -> "stream",
        "stream_id" -> 5,
        "subject" -> topic,
        "display_recipient" -> "広場"
      )
    )

  def whisper(content: String, sender: Int = 2, others: Seq[Int] = Nil): Unit =
    event(
      sender,
      Nil,
      content,
      ujson.Obj(
        "type" -> "private",
        "display_recipient" ->
          (Seq(1, sender) ++ others).map(id => ujson.Obj("id" -> id)),
        "subject" -> ""
      )
    )

  def next(within: FiniteDuration = 40.seconds): Posted =
    Option(posted.poll(within.toMillis, TimeUnit.MILLISECONDS))
      .getOrElse(sys.error("nothing posted"))

  private def event(
      sender: Int,
      flags: Seq[String],
      content: String,
      rest: ujson.Obj
  ): Unit = {
    val message = ujson.copy(rest)
    message("sender_id") = sender
    message("sender_full_name") = s"人$sender"
    message("content") = content
    events.put(
      ujson.Obj(
        "type" -> "message",
        "id" -> eventId.incrementAndGet(),
        "message" -> message,
        "flags" -> flags
      )
    )
  }

  private def handle(exchange: HttpExchange): Unit = {
    val path = exchange.getRequestURI.getPath.stripPrefix("/api/v1")
    val body = String(exchange.getRequestBody.readAllBytes, "UTF-8")
    val failure =
      Option(failures.peek).filter((at, _, _) => at == path).map(_ => failures.poll())
    val (status, reply) =
      if (
        exchange.getRequestHeaders.getFirst("Authorization") !=
          "Basic c29yYS1ib3RAZXhhbXBsZS5jb206a2V5"
      )
        401 -> """{"result":"error","code":"INVALID_API_KEY","msg":"Invalid API key"}"""
      else
        failure.fold(200 -> ujson.write(respond(path, body)))(
          (_, code, text) => code -> text
        )
    val bytes = reply.getBytes("UTF-8")
    exchange.sendResponseHeaders(status, bytes.length)
    exchange.getResponseBody.write(bytes)
    exchange.close()
  }

  private def respond(path: String, body: String): ujson.Value =
    path match {
      case "/users/me" => ujson.Obj("user_id" -> 1, "full_name" -> "ソラマメ")
      case "/register" =>
        ujson.Obj(
          "queue_id" -> s"q${registered.incrementAndGet()}",
          "last_event_id" -> -1
        )
      case "/events" =>
        ujson.Obj(
          "events" ->
            Option(events.poll(300, TimeUnit.MILLISECONDS))
              .fold(ujson.Arr(ujson.Obj("type" -> "heartbeat", "id" -> eventId.get)))(
                ujson.Arr(_)
              )
        )
      case "/messages" =>
        val fields =
          body
            .split("&")
            .map(_.split("=", 2))
            .collect { case Array(name, value) =>
              name -> URLDecoder.decode(value, "UTF-8")
            }
            .toMap
        posted.put(
          Posted(
            s"${fields("type")} ${fields("to")}",
            fields.getOrElse("topic", ""),
            fields("content")
          )
        )
        ujson.Obj("id" -> 1)
      case s"/users/$id" => ujson.Obj("user" -> ujson.Obj("is_bot" -> (id == "9")))
      case _             => ujson.Obj()
    }
}
