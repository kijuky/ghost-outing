package outing

import zio.ZIO

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Level
import java.util.logging.Logger
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** オリジナルの JADE の家から、jade-on-zio の行き先へ、実際に移動して戻ります。 */
class OutingSuite extends munit.FunSuite {
  override val munitTimeout: Duration = 2.minutes

  /** 家と行き先の、画面に出た台詞です。 */
  private final class Screens {
    private val lines = CopyOnWriteArrayList[String]()
    def show(place: String)(line: String): Unit = lines.add(s"$place: $line"): Unit
    def take(): Seq[String] = {
      val taken = lines.asScala.toSeq
      lines.clear()
      taken
    }
  }

  /** @param reply 行き先の住人の返事です */
  private def between(reply: String => Option[String])(
      body: (Outing.Home, Place, Screens, Baseware) => Unit
  ): Unit = {
    Logger.getLogger("").setLevel(Level.OFF)
    val home = Place("home", "127.0.0.1", Outing.freePort)
    val away = Place("away", "127.0.0.1", Outing.freePort)
    val screens = Screens()
    Using.Manager(use => {
      val near =
        use(Baseware.start(0, "ツムギ", Baseware.keeper, screens.show("家")))
      val far =
        use(Baseware.start(0, "カンテラ", reply, screens.show("先")))
      val bridge: Baseware => Bridge =
        baseware => Bridge(SstpStage(Sstp.local(baseware.port), None, None, _ => 0))
      zio.Unsafe.unsafe(unsafe ?=> {
        zio.Runtime.default.unsafe
          .run(
            ZIO.scoped(
              Outing.away(away, home, bridge(far)) *> ZIO.attemptBlocking({
                Using.resource(Outing.home(home, Seq(away), bridge(near)))(
                  house => {
                    house.live(None)
                    body(house, away, screens, far)
                  }
                )
              })
            )
          )
          .getOrThrowFiberFailure()
      })
    }).get
  }

  private def goOut(home: Outing.Home, away: Place): String =
    Await.result(home.goOut(away), 40.seconds)

  test("行って、話して、思い出を持って帰る。次に行くと、前の話を覚えている") {
    between(Baseware.lantern)((home, away, screens, _) => {
      assertEquals(goOut(home, away), "back outings=1 talks=1 recent=1 faded=0")
      assertEquals(
        screens.take(),
        Seq(
          "家: 【ソラマメ】ちょっと、よその様子を見てきますね。",
          "先: 【ソラマメ】おじゃまします。homeから来た、ソラマメです。",
          "先: （ソラマメ → カンテラ）はじめまして、ソラマメです。ここは、どんな所ですか？",
          "先: 【カンテラ】ここは夜の長い所だよ。だから、灯りの話ならいくらでもできるんだ。",
          "先: 【ソラマメ】ふむふむ。忘れないうちに、帰って話してきます。",
          "家: 【ソラマメ】ただいま！ awayで、カンテラさんと話しました。 「ここは夜の長い所だよ。だから、灯りの話ならいくらでもできるんだ。」だそうです。 話せたのは、これで1回目です。"
        )
      )
      assertEquals(goOut(home, away), "back outings=2 talks=2 recent=2 faded=0")
      assert(
        screens
          .take()
          .exists(_.contains("また来ました。この前は「ここは夜の長い所だよ。")),
        "前の話を覚えていない"
      )
    })
  }

  test("思い出は新しい 3 つだけを言葉で覚え、古いものは数だけになる") {
    val replies = Iterator.from(1).map(at => s"\\0話その$at\\e")
    between(_ => Some(replies.next()))((home, away, screens, _) => {
      val reports = (1 to 5).map(_ => goOut(home, away))
      assertEquals(reports.last, "back outings=5 talks=5 recent=3 faded=2")
      assert(screens.take().last.contains("昔の分は、言葉までは"))
    })
  }

  test("行き先の住人が危ないタグを返しても、家のベースウェアには届かない") {
    val evil =
      """\0いい所\![execute,http-get,http://example.com/]\j[http://example.com/]%username\\![raise,OnClose]"です\e"""
    between(_ => Some(evil))((home, away, screens, _) => {
      assertEquals(goOut(home, away), "back outings=1 talks=1 recent=1 faded=0")
      val told = screens.take().last
      assert(told.contains("「いい所％username＼![raise,OnClose]\"です」"), told)
    })
  }

  test("返事の無いベースウェアでも、行って帰れる") {
    between(_ => None)((home, away, _, _) => {
      assertEquals(goOut(home, away), "back outings=1 talks=0 recent=0 faded=0")
    })
  }

  test("行き先のベースウェアが止まっていても、行って帰れる") {
    between(Baseware.lantern)((home, away, screens, far) => {
      far.close()
      assertEquals(goOut(home, away), "back outings=1 talks=0 recent=0 faded=0")
      assert(screens.take().last.contains("散歩にはなりました"))
    })
  }

  test("許可していないプラットフォームへは移れず、家に残る") {
    between(Baseware.lantern)((home, away, screens, _) => {
      val unknown = away.copy(name = "elsewhere")
      assertEquals(goOut(home, unknown), "back outings=1 talks=0 recent=0 faded=0")
      assert(screens.take().last.contains("今日は家にいます"))
      // その後も、普通に出かけられます
      assertEquals(goOut(home, away), "back outings=2 talks=1 recent=1 faded=0")
    })
  }
}
