package outing

import zio.Exit
import zio.Scope
import zio.ZIO

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import scala.concurrent.duration.*
import scala.util.Using

/** Zulip に住むゴーストが、実際に行き先へ移動して戻るまでです。Zulip とベースウェアは模擬サーバーです。 */
class DwellingSuite extends munit.FunSuite {
  override val munitTimeout: Duration = 4.minutes

  private def run[A](effect: ZIO[Any, Throwable, A]): A =
    zio.Unsafe.unsafe(unsafe ?=>
      zio.Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    )

  /** 止めたり、起動し直したりできる家と行き先です。 */
  private final class World(diary: Path) {
    Logger.getLogger("").setLevel(Level.OFF)
    val zulip = FakeZulip()
    private val own = Place("home", "127.0.0.1", Outing.freePort)
    private val away = Place("away", "127.0.0.1", Outing.freePort)

    /** 行き先の住人は、これを 1 つもらうまで返事をしません。その間、ゴーストは行き先に居ます。 */
    val answers = Semaphore(0)

    /** ゴーストが行き先で話しかけると、入ります。 */
    val visited = LinkedBlockingQueue[String]()
    def visit(): String =
      Option(visited.poll(40, TimeUnit.SECONDS)).getOrElse(fail("not visited"))

    private val baseware =
      Baseware.start(
        0,
        "カンテラ",
        sentence => {
          visited.put(sentence)
          answers.acquire()
          Baseware.lantern(sentence)
        },
        _ => ()
      )

    def startAway(): AutoCloseable = {
      val bridge =
        Bridge(SstpStage(Sstp.local(baseware.port), None, None, _ => 0))
      val scope = run(Scope.make)
      run(scope.extend(Outing.away(away, own, bridge))): Unit
      () => run(scope.close(Exit.unit))
    }

    def startHome(): AutoCloseable = {
      val client = zulip.client()
      val book = Diary(Some(diary))
      val stage =
        ChatStage(client, () => book.current.place, Dwelling.Ghost, 5.seconds)
      val home = Outing.home(own, Seq(away), Bridge(stage, book.keep))
      val dwelling = Dwelling(home, client, book, Seq(away))
      dwelling.start()
      Thread.ofVirtual.start(() => {
        client.listen(heard => {
          Thread.ofVirtual.start(() => dwelling.hear(heard)): Unit
        })
      }): Unit
      () => {
        client.close()
        home.close()
        // JADE の停止は非同期です。ポートが空くまで待ちます
        Iterator
          .continually(
            Using(java.net.ServerSocket(own.port))(_ => ()).isSuccess
          )
          .takeWhile(!_)
          .take(200)
          .foreach(_ => Thread.sleep(50))
        Thread.sleep(500)
      }
    }

    /** 話しかけて、同じ場所に返ってきた答えです。 */
    def ask(content: String): String = {
      zulip.say(s"@**ソラマメ** $content")
      val posted = zulip.next()
      assertEquals((posted.to, posted.topic), ("stream 5", "雑談"))
      posted.content
    }
  }

  private val world = FunFixture[World](
    _ => World(Files.createTempDirectory("diary").resolve("diary.properties")),
    _.zulip.close()
  )

  world.test("Zulip で話し、出かけている間は留守だと答え、帰って土産話をする") { world =>
    Using.Manager(use => {
      use(world.startAway())
      use(world.startHome())
      assertEquals(world.ask("こんにちは"), "こんにちは、人2さん。ソラマメはここに居ますよ。")
      assert(world.ask("思い出を聞かせて").startsWith("まだ、よその子と"))
      assertEquals(world.ask("お出かけして"), "ちょっと、よその様子を見てきますね。")
      assertEquals(world.visit(), "はじめまして、ソラマメです。ここは、どんな所ですか？")
      assertEquals(world.ask("こんにちは"), "ソラマメは、awayへお出かけ中です。")
      // まだ行き先で話している最中です。2 人にはしません
      assertEquals(world.ask("迎えに行くよ"), "ソラマメは無事でした。もうすぐ帰るそうです。")
      world.answers.release()
      assertEquals(
        world.zulip.next().content,
        "ただいま！\nawayで、カンテラさんと話しました。\n「ここは夜の長い所だよ。だから、灯りの話ならいくらでもできるんだ。」だそうです。\n話せたのは、これで1回目です。"
      )
      assertEquals(
        world.ask("思い出を聞かせて"),
        "awayで、カンテラさんが「ここは夜の長い所だよ。だから、灯りの話ならいくらでもできるんだ。」と言っていました。"
      )
    }).get
  }

  world.test("留守の間に家を起動し直しても 2 人にならず、呼べば帰ってくる") { world =>
    Using.Manager(use => {
      use(world.startAway())
      val before = world.startHome()
      world.ask("お出かけして"): Unit
      world.visit(): Unit
      before.close()
      // 家が止まっている間に帰ろうとして、行き先に残ります
      world.answers.release()
      use(world.startHome())
      assertEquals(world.ask("こんにちは"), "ソラマメは、awayへお出かけ中です。")
      val told =
        Iterator
          .continually({
            // 1 回目の試みが諦めるまでは、声をかけても、まだ動きません
            Thread.sleep(8000)
            world.zulip.say("@**ソラマメ** 帰っておいで")
            Seq(world.zulip.next(), world.zulip.next(20.seconds)).map(_.content)
          })
          .take(5)
          .flatten
          .find(_.startsWith("ただいま！"))
      assert(told.exists(_.contains("カンテラさんと話しました")), told)
      assertEquals(world.ask("こんにちは"), "こんにちは、人2さん。ソラマメはここに居ますよ。")
    }).get
  }

  world.test("行き先が止まって失われたら、出かける前の記憶で迎える。家を起動し直しても覚えている") { world =>
    val away = world.startAway()
    val first = world.startHome()
    world.answers.release()
    world.ask("お出かけして"): Unit
    assert(world.zulip.next().content.startsWith("ただいま！"))
    world.visit(): Unit
    first.close()
    // 行き先で、前のゴーストの名前が空くまで待ちます
    Thread.sleep(4000)
    Using.resource(world.startHome())(_ => {
      assert(world.ask("思い出を聞かせて").contains("カンテラさんが"))
      world.ask("お出かけして"): Unit
      assert(world.visit().startsWith("また来ました。"))
      away.close()
      assert(world.ask("帰っておいで").contains("返事がありません"))
      assert(world.ask("迎えに行く").contains("出かける前の記憶"))
      assert(world.ask("思い出を聞かせて").contains("カンテラさんが"))
    })
  }

  test("Zulip を行き先にもできる。待っている間に話した人の言葉が、返事になる") {
    Using.resource(FakeZulip())(zulip => {
      val client = zulip.client()
      val stage =
        ChatStage(client, () => Some("channel/5/雑談"), "", 10.seconds)
      Thread.ofVirtual.start(() => {
        client.listen(heard => stage.answers(heard): Unit)
      }): Unit
      val spoken = LinkedBlockingQueue[Either[String, Spoken]]()
      Thread.ofVirtual.start(() => {
        spoken.put(stage.talk("ソラマメ", "はじめまして"))
      }): Unit
      assertEquals(zulip.next().content, "【ソラマメ】はじめまして")
      zulip.say("いらっしゃい")
      assertEquals(spoken.take(), Right(Spoken("人2", "いらっしゃい")))
      client.close()
    })
  }
}
