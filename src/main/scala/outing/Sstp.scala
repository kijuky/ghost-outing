package outing

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import scala.util.Try
import scala.util.Using

/** SSTP のリクエストです。値に制御文字があると作れないので、ヘッダーを差し込めません。 */
final case class SstpRequest(command: String, headers: Seq[(String, String)]) {
  require(
    (command +: headers.flatMap((name, value) => Seq(name, value)))
      .forall(!_.exists(_.isControl)),
    "SSTP headers cannot have control characters"
  )

  def bytes: Array[Byte] =
    (command +: headers.map((name, value) => s"$name: $value"))
      .mkString("", "\r\n", "\r\n\r\n")
      .getBytes(StandardCharsets.UTF_8)
}

object SstpRequest {
  // SecurityLevel は、このゴーストの言葉ではなく、よそから来たものだとベースウェアに伝えます。
  // 橋渡し役が localhost から送るので、書かないとローカルのリクエストに見えます
  private def common(sender: String, ghost: Option[String]) =
    Seq(
      "Charset" -> "UTF-8",
      "Sender" -> sender,
      "SecurityLevel" -> "external"
    ) ++ ghost.map("ReceiverGhostName" -> _)

  /** `script` を、`body` の体で話してもらいます。前の台詞は、終わるまで待ちます。 */
  def send(sender: String, script: String, body: Option[String]): SstpRequest =
    SstpRequest(
      "SEND SSTP/1.4",
      common(sender, body) ++ Seq("Option" -> "nobreak", "Script" -> script)
    )

  /** `sentence` を、`resident` に話しかけます。 */
  def communicate(
      sender: String,
      sentence: String,
      resident: Option[String]
  ): SstpRequest =
    SstpRequest(
      "COMMUNICATE SSTP/1.1",
      common(sender, resident) :+ "Sentence" -> sentence
    )

  /** 今いるゴーストの名前を尋ねます。 */
  val name: SstpRequest =
    SstpRequest("EXECUTE SSTP/1.1", common("sstp-bridge", None) :+ "Command" -> "GetName")
}

/** SSTP のレスポンスです。ヘッダーの名前は、小文字にそろえます。 */
final case class SstpResponse(
    status: Int,
    headers: Map[String, String],
    body: String
) {
  def isSuccess: Boolean = 200 <= status && status < 300
}

object SstpResponse {
  private val Status = """SSTP/\S+\s+(\d{3}).*""".r

  def read(bytes: Array[Byte]): Option[SstpResponse] = {
    val declared =
      split(String(bytes, StandardCharsets.ISO_8859_1))
        .flatMap((_, headers, _) => headers.get("charset"))
        .flatMap(name => Try(Charset.forName(name)).toOption)
        .getOrElse(StandardCharsets.UTF_8)
    split(String(bytes, declared)).collect {
      case (Status(code), headers, body) =>
        SstpResponse(code.toInt, headers, body)
    }
  }

  private def split(
      text: String
  ): Option[(String, Map[String, String], String)] = {
    val (head, rest) = text.linesIterator.toSeq.span(_.nonEmpty)
    head.headOption.map(status => {
      val headers =
        head.tail
          .map(_.split(":", 2))
          .collect { case Array(name, value) =>
            name.trim.toLowerCase -> value.trim
          }
      (status, headers.toMap, rest.drop(1).mkString("\n"))
    })
  }
}

/** ベースウェアとの SSTP の会話です。 */
trait Sstp {
  def exchange(request: SstpRequest): Try[SstpResponse]
}

object Sstp {
  private val MostBytes = 64 * 1024

  /** このマシンの `port` で待ち受けているベースウェアです。ほかのマシンには、つなぎません。 */
  def local(port: Int): Sstp =
    request => {
      Using(Socket())(socket => {
        socket.connect(
          InetSocketAddress(InetAddress.getLoopbackAddress, port),
          3000
        )
        // nobreak は、前の台詞が終わるまでレスポンスを待たせることがあります
        socket.setSoTimeout(60000)
        socket.getOutputStream.write(request.bytes)
        socket.getOutputStream.flush()
        val read = socket.getInputStream.readNBytes(MostBytes)
        SstpResponse.read(read).getOrElse(sys.error("not an SSTP response"))
      })
    }
}
