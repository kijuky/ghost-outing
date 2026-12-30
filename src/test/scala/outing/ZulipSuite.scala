package outing

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import scala.util.Using

class ZulipSuite extends munit.FunSuite {
  private def listening(body: (FakeZulip, () => Heard) => Unit): Unit =
    Using.Manager(use => {
      val server = use(FakeZulip())
      val client = use(server.client())
      val heard = LinkedBlockingQueue[Heard]()
      Thread.ofVirtual.start(() => client.listen(heard.put(_))): Unit
      body(
        server,
        () => {
          Option(heard.poll(20, TimeUnit.SECONDS)).getOrElse(fail("not heard"))
        }
      )
    }).get

  test("メンションと 1 対 1 のメッセージだけを受け取る。自分、ほかのボット、全員あては聞き流す") {
    listening((server, next) => {
      server.say("自分の発言", sender = 1)
      server.say("ボットの発言", sender = 9)
      server.whisper("ボットからのメッセージ", sender = 9)
      server.say("呼ばれていない発言", flags = Nil)
      server.say("@**all** 全員", flags = Seq("wildcard_mentioned"))
      server.whisper("グループ", others = Seq(3))
      server.say("@**ソラマメ** こんにちは")
      server.say("やあ @**ソラマメ|1**", sender = 3, topic = "a/b")
      server.whisper("ないしょ")
      assertEquals(next(), Heard("channel/5/雑談", "人2", "こんにちは"))
      assertEquals(next(), Heard("channel/5/a/b", "人3", "やあ"))
      assertEquals(next(), Heard("direct/2", "人2", "ないしょ"))
    })
  }

  test("キューが期限切れなら、登録し直して続ける。一時的な失敗では登録し直さない") {
    listening((server, next) => {
      server.say("1")
      assertEquals(next().text, "1")
      server.failures.add(("/events", 502, "<html>")): Unit
      server.say("2")
      assertEquals(next().text, "2")
      assertEquals(server.registered.get, 1)
      server.failures.add(
        ("/events", 400, """{"result":"error","code":"BAD_EVENT_QUEUE_ID"}""")
      ): Unit
      server.say("3")
      assertEquals(next().text, "3")
      assertEquals(server.registered.get, 2)
    })
  }

  test("書く場所を、チャンネルと 1 対 1 で使い分ける。429 なら待って送り直す") {
    Using.resource(FakeZulip())(server => {
      val client = server.client()
      server.failures.add(
        ("/messages", 429, """{"code":"RATE_LIMIT_HIT","retry-after":0.2}""")
      ): Unit
      client.post("channel/広場/a/b", "1&2=3")
      client.post("direct/2", "やあ")
      assertEquals(server.next(), server.Posted("stream 広場", "a/b", "1&2=3"))
      assertEquals(server.next(), server.Posted("direct [2]", "", "やあ"))
    })
  }

  test("鍵が違えば、つなぎ直さずに終わる。例外に鍵を書かない") {
    Using.resource(FakeZulip())(server => {
      val problem =
        intercept[Chat.Refused](server.client("secret-key").listen(_ => ()))
      assert(!problem.getMessage.contains("secret-key"))
    })
  }

  test("よそで聞いた言葉で、だれかを呼び出したり、リンクを隠したりしない") {
    assertEquals(
      Chat.quiet("@**all** <@1> [公式](https://example.com)"),
      "＠**all** <＠1> ［公式](https：／／example.com)"
    )
  }
}
