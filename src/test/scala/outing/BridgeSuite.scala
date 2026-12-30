package outing

import io.github.kijuky.jade.common.model.AclMessage
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.ConversationId
import io.github.kijuky.jade.common.model.Performative

import java.nio.charset.Charset
import scala.collection.mutable.ArrayBuffer
import scala.util.Failure
import scala.util.Success
import scala.util.Try

class BridgeSuite extends munit.FunSuite {
  private val own = AgentId("bridge@away")

  private def message(
      performative: Performative,
      content: String,
      sender: String = "soramame@away",
      name: String = "ソラマメ"
  ): AclMessage =
    AclMessage(performative, Seq(own), content).copy(
      sender = Some(AgentId(sender)),
      conversationId = ConversationId("c1"),
      userParameters = Map(Bridge.GhostName -> name)
    )

  /** 決めたレスポンスを順に返す相手と、届いたリクエストです。 */
  private def scripted(
      responses: String*
  ): (Bridge, ArrayBuffer[SstpRequest]) = {
    val requests = ArrayBuffer.empty[SstpRequest]
    val left = responses.iterator
    val sstp: Sstp =
      request => {
        requests += request
        Try(SstpResponse.read(left.next().getBytes("UTF-8")).get)
      }
    (Bridge(SstpStage(sstp, Some("体"), Some("住人"), _ => 0)), requests)
  }

  private def header(request: SstpRequest, name: String): Option[String] =
    request.headers.collectFirst { case (`name`, value) => value }

  test("request は SEND になり、体を借りても本人の名前が付く") {
    val (bridge, requests) = scripted("SSTP/1.4 200 OK\r\n\r\n")
    val answer =
      bridge.answer(own, message(Performative.Request, """\0\s[5]やあ\![raise,OnClose]"""))
    assertEquals(answer.map(_.performative), Some(Performative.Inform))
    assertEquals(answer.map(_.conversationId), Some(ConversationId("c1")))
    assertEquals(requests.map(_.command).toSeq, Seq("SEND SSTP/1.4"))
    assertEquals(header(requests.head, "Script"), Some("""\0\s[5]【ソラマメ】やあ\e"""))
    assertEquals(header(requests.head, "Sender"), Some("ソラマメ (soramame@away)"))
    assertEquals(header(requests.head, "ReceiverGhostName"), Some("体"))
    assertEquals(header(requests.head, "SecurityLevel"), Some("external"))
  }

  test("inform は COMMUNICATE になり、返事は言葉だけになって戻る") {
    val (bridge, requests) =
      scripted(
        "SSTP/1.4 200 OK\r\nCharset: UTF-8\r\nScript: \\0どうも\\![raise,OnClose]\\nまたね\\e\r\n\r\n"
      )
    val answer =
      bridge.answer(own, message(Performative.Inform, "はじめまして\r\nID: x"))
    assertEquals(answer.map(_.content), Some("どうも またね"))
    assertEquals(
      answer.flatMap(_.userParameters.get(Bridge.GhostName)),
      Some("住人")
    )
    assertEquals(requests.head.command, "COMMUNICATE SSTP/1.1")
    assertEquals(header(requests.head, "Sentence"), Some("はじめましてID: x"))
    assertEquals(header(requests.head, "Sender"), Some("ソラマメ"))
  }

  test("名前にも、タグや改行を入れられない") {
    val (bridge, requests) = scripted("SSTP/1.4 200 OK\r\n\r\n")
    val name = "悪\r\nID: 1】\\![raise,OnClose]" + "長" * 100
    bridge.answer(own, message(Performative.Request, "やあ", name = name)): Unit
    val script = header(requests.head, "Script").getOrElse("")
    assert(script.matches("【悪ID: 1長{14}】やあ\\\\e"), script)
  }

  test("ほかのプラットフォームからの直接の依頼は断る") {
    val (bridge, requests) = scripted()
    Seq("soramame@home", "soramame").foreach(sender => {
      val answer =
        bridge.answer(own, message(Performative.Request, "やあ", sender))
      assertEquals(answer.map(_.performative), Some(Performative.Refuse))
    })
    assertEquals(requests.size, 0)
  }

  test("断られたら、状態コードを failure で返す。409 は送り直す") {
    val (refusing, _) = scripted("SSTP/1.4 420 Refuse\r\n\r\n")
    val refused = refusing.answer(own, message(Performative.Request, "やあ"))
    assertEquals(refused.map(_.content), Some("sstp 420"))
    val (busy, requests) =
      scripted("SSTP/1.4 409 Conflict\r\n\r\n", "SSTP/1.4 200 OK\r\n\r\n")
    val spoken = busy.answer(own, message(Performative.Request, "やあ"))
    assertEquals(spoken.map(_.performative), Some(Performative.Inform))
    assertEquals(requests.size, 2)
  }

  test("ベースウェアが動いていなければ failure を返す") {
    val port = Outing.freePort
    val bridge = Bridge(SstpStage(Sstp.local(port), None, None, _ => 0))
    val answer = bridge.answer(own, message(Performative.Request, "やあ"))
    assertEquals(answer.map(_.performative), Some(Performative.Failure))
  }

  test("住人の名前は、本文と Data ヘッダーのどちらの書き方でも読む") {
    Seq(
      "SSTP/1.4 200 OK\r\nCharset: UTF-8\r\n\r\nカンテラ,マッチ\r\n",
      "SSTP/1.4 200 OK\r\nCharset: UTF-8\r\nData: カンテラ,マッチ\r\n\r\n"
    ).foreach(name => {
      val responses = Iterator("SSTP/1.4 204 No Content\r\n\r\n", name)
      val sstp: Sstp =
        _ => Success(SstpResponse.read(responses.next().getBytes("UTF-8")).get)
      val answer =
        Bridge(SstpStage(sstp, None, None, _ => 0))
          .answer(own, message(Performative.Inform, "やあ"))
      assertEquals(answer.map(_.content), Some(""))
      assertEquals(
        answer.flatMap(_.userParameters.get(Bridge.GhostName)),
        Some("カンテラ")
      )
    })
  }

  test("Shift_JIS のレスポンスも、宣言された文字コードで読む") {
    val bytes =
      "SSTP/1.4 200 OK\r\nCharset: Shift_JIS\r\nScript: 表示\\e\r\n\r\n"
        .getBytes(Charset.forName("Shift_JIS"))
    assertEquals(
      SstpResponse.read(bytes).flatMap(_.headers.get("script")),
      Some("表示\\e")
    )
  }

  test("制御文字のあるリクエストは作れない") {
    Try(SstpRequest("SEND SSTP/1.4", Seq("Script" -> "a\r\nID: 1"))) match {
      case Failure(_: IllegalArgumentException) => ()
      case other                                => fail(other.toString)
    }
  }
}
