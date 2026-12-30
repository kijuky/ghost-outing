package outing

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.charset.StandardCharsets
import java.time.Duration
import scala.annotation.tailrec
import scala.util.Try

/** JSON を返す API です。上限に当たったら (429)、言われた時間だけ待って、送り直します。
  *
  * @param base `https://chat.example.com/api/v1` のような、共通の部分です
  * @param headers 毎回付けるヘッダーです。鍵が入るので、ログにも例外にも出しません
  */
final class Web(base: String, headers: Map[String, String]) {
  private val client =
    HttpClient.newBuilder.connectTimeout(Duration.ofSeconds(10)).build()

  def get(path: String, seconds: Int = 20): Web.Reply =
    send(path, seconds)(_.GET())

  def form(path: String, fields: (String, String)*): Web.Reply =
    send(path, 20)(
      _.header("Content-Type", "application/x-www-form-urlencoded")
        .POST(BodyPublishers.ofString(Web.query(fields*)))
    )

  def json(path: String, body: ujson.Value): Web.Reply =
    send(path, 20)(
      _.header("Content-Type", "application/json")
        .POST(BodyPublishers.ofString(ujson.write(body)))
    )

  private def send(path: String, seconds: Int)(
      complete: HttpRequest.Builder => HttpRequest.Builder
  ): Web.Reply = {
    val started =
      HttpRequest
        .newBuilder(URI.create(s"$base$path"))
        .timeout(Duration.ofSeconds(seconds))
    val request =
      complete(headers.foldLeft(started) { case (made, (name, value)) =>
        made.header(name, value)
      }).build()
    send(request, tries = 4)
  }

  @tailrec
  private def send(request: HttpRequest, tries: Int): Web.Reply = {
    val response = client.send(request, BodyHandlers.ofString())
    val reply =
      Web.Reply(
        response.statusCode,
        Try(ujson.read(response.body)).getOrElse(ujson.Null)
      )
    if (reply.status == 429 && tries > 1) {
      Thread.sleep(Web.wait(response, reply))
      send(request, tries - 1)
    } else reply
  }
}

object Web {

  final case class Reply(status: Int, body: ujson.Value) {
    def isSuccess: Boolean = status / 100 == 2

    def text(name: String): Option[String] =
      body.objOpt.flatMap(_.get(name)).flatMap(_.strOpt)

    def number(name: String): Option[Double] =
      body.objOpt.flatMap(_.get(name)).flatMap(_.numOpt)

    /** 成功していなければ、状態コードと `code` だけを書いた例外にします。 */
    def orFail(what: String): Reply =
      if (isSuccess) this
      else {
        val code = text("code").fold("")(code => s" $code")
        sys.error(s"$what: HTTP $status$code")
      }
  }

  def query(fields: (String, String)*): String =
    fields
      .map((name, value) => {
        s"$name=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
      })
      .mkString("&")

  // Zulip は本文の retry-after、Discord は本文の retry_after と Retry-After ヘッダーで、秒数を返します
  private def wait(response: HttpResponse[String], reply: Reply): Long = {
    val seconds =
      reply
        .number("retry_after")
        .orElse(reply.number("retry-after"))
        .orElse({
          response.headers.firstValue("Retry-After").map(_.toDoubleOption).orElse(None)
        })
        .getOrElse(5.0)
    (math.min(seconds, 120.0) * 1000).toLong + 100
  }
}
