package outing

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

class DiscordSuite extends munit.FunSuite {
  private final class Fixture(val server: FakeDiscord, val client: Discord) {
    val heard = LinkedBlockingQueue[Heard]()
    val ended = Promise[Unit]()
    Thread.ofVirtual.start(() => {
      ended.complete(Try(client.listen(heard.put(_))))
    }): Unit

    def next(): Heard =
      Option(heard.poll(20, TimeUnit.SECONDS)).getOrElse(fail("not heard"))

    /** 接続を受け、最初の一言を受け取ります。 */
    def accept(interval: Int = 45000): (Gateway, ujson.Value) = {
      val gateway = server.accept()
      gateway.send(10, ujson.Obj("heartbeat_interval" -> interval))
      (gateway, gateway.next())
    }

    def ready(gateway: Gateway): Unit =
      gateway.send(
        0,
        ujson.Obj(
          "user" -> ujson.Obj("id" -> "100"),
          "session_id" -> "s1",
          "resume_gateway_url" -> s"${server.gateway}/resume"
        ),
        Some(1),
        "READY"
      )
  }

  private def connected(all: Boolean = false, token: String = "token")(
      body: Fixture => Unit
  ): Unit =
    Using.Manager(use => {
      val server = use(FakeDiscord())
      body(Fixture(server, use(server.client(all, token))))
    }).get

  private def message(
      content: String,
      author: ujson.Obj = ujson.Obj("id" -> "2", "username" -> "taro"),
      guild: Boolean = true,
      mentions: Seq[String] = Nil,
      more: (String, ujson.Value)*
  ): ujson.Value = {
    val made =
      ujson.Obj(
        "channel_id" -> "7",
        "author" -> author,
        "content" -> content,
        "mentions" -> mentions.map(id => ujson.Obj("id" -> id))
      )
    if (guild) made("guild_id") = "5"
    more.foreach((name, value) => made(name) = value)
    made
  }

  test("DM とメンションだけを受け取る。自分、ボット、Webhook は聞き流す") {
    connected()(fixture => {
      val (gateway, identify) = fixture.accept()
      assertEquals(identify("op").num, 2.0)
      assertEquals(identify("d")("token").str, "token")
      // GUILD_MESSAGES と DIRECT_MESSAGES だけで、特権の Intent は求めません
      assertEquals(identify("d")("intents").num.toInt, 512 + 4096)
      fixture.ready(gateway)
      val bot = ujson.Obj("id" -> "3", "username" -> "b", "bot" -> true)
      Seq(
        message("", mentions = Nil),
        message("<@100> ボット", bot, mentions = Seq("100")),
        message("自分", ujson.Obj("id" -> "100", "username" -> "me"), guild = false),
        message("<@100> Webhook", mentions = Seq("100"), more = "webhook_id" -> "9"),
        message("<@100> やあ", mentions = Seq("100")),
        message(
          "ないしょ",
          ujson.Obj("id" -> "2", "username" -> "taro", "global_name" -> "太郎"),
          guild = false
        )
      ).zipWithIndex.foreach((data, at) => {
        gateway.send(0, data, Some(at + 2), "MESSAGE_CREATE")
      })
      assertEquals(fixture.next(), Heard("7", "taro", "やあ"))
      assertEquals(fixture.next(), Heard("7", "太郎", "ないしょ"))
    })
  }

  test("切れたら、再開用の URL と最後の番号で、続きから受け取る") {
    connected()(fixture => {
      val (first, _) = fixture.accept()
      fixture.ready(first)
      first.send(0, message("1", guild = false), Some(8), "MESSAGE_CREATE")
      assertEquals(fixture.next().text, "1")
      first.send(7, ujson.Null)
      val (second, resume) = fixture.accept()
      assert(second.path.startsWith("/resume/?v=10"), second.path)
      assertEquals(resume("op").num, 6.0)
      assertEquals(resume("d")("session_id").str, "s1")
      assertEquals(resume("d")("seq").num, 8.0)
      second.send(0, message("2", guild = false), Some(9), "MESSAGE_CREATE")
      assertEquals(fixture.next().text, "2")
      // 閉じ方が分からないときも、続きから始めます
      second.close(4000)
      val (third, again) = fixture.accept()
      assertEquals(again("d")("seq").num, 9.0)
      // 続きから始められないと言われたら、最初からやり直します
      third.send(9, ujson.False)
      val (fourth, identify) = fixture.accept()
      assertEquals(identify("op").num, 2.0)
      assert(fourth.path.startsWith("/?v=10"), fourth.path)
    })
  }

  test("ハートビートを送り、答えが無ければつなぎ直す") {
    connected()(fixture => {
      val gateway = fixture.server.accept()
      gateway.send(10, ujson.Obj("heartbeat_interval" -> 500))
      assertEquals(gateway.next()("op").num, 2.0)
      fixture.ready(gateway)
      val beat = gateway.read()
      assertEquals(beat("op").num, 1.0)
      gateway.send(11, ujson.Null)
      val last =
        Iterator.continually(gateway.read()).find(_("d").numOpt.contains(1.0))
      assert(last.nonEmpty)
      // もう答えません
      val (_, resume) = fixture.accept()
      assertEquals(resume("op").num, 6.0)
    })
  }

  test("つなぎ直しても直らない閉じ方と、違うトークンでは、終わる") {
    connected()(fixture => {
      val (gateway, _) = fixture.accept()
      gateway.close(4014)
      val problem =
        intercept[Chat.Refused](Await.result(fixture.ended.future, 10.seconds))
      assert(problem.getMessage.contains("Message Content Intent"))
    })
    connected(token = "secret-token")(fixture => {
      val problem =
        intercept[Chat.Refused](Await.result(fixture.ended.future, 10.seconds))
      assert(!problem.getMessage.contains("secret-token"))
    })
  }

  test("設定すれば、普通の発言にも反応する") {
    connected(all = true)(fixture => {
      val (gateway, identify) = fixture.accept()
      assertEquals(identify("d")("intents").num.toInt, 512 + 4096 + 32768)
      fixture.ready(gateway)
      gateway.send(0, message("ひとりごと"), Some(2), "MESSAGE_CREATE")
      assertEquals(fixture.next().text, "ひとりごと")
    })
  }

  test("だれも呼び出さない設定で書く。429 なら待って送り直す") {
    Using.resource(FakeDiscord())(server => {
      server.failures.add((429, """{"retry_after":0.2,"global":false}""")): Unit
      server.client().post("7", "@everyone")
      val posted = server.posted.poll(5, TimeUnit.SECONDS)
      assertEquals(posted("path").str, "/channels/7/messages")
      assertEquals(posted("allowed_mentions"), ujson.Obj("parse" -> ujson.Arr()))
      intercept[IllegalArgumentException](server.client().post("../users", "x"))
    })
  }
}
