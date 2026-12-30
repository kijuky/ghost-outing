package outing

import zio.ZIO

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Level
import java.util.logging.Logger
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** 家と行き先を起動して、ゴーストを送り出します。 */
trait Travel {
  /** 家と行き先の、画面に出た台詞です。 */
  final class Screens {
    private val lines = CopyOnWriteArrayList[String]()
    def show(place: String)(line: String): Unit = lines.add(s"$place: $line"): Unit
    def take(): Seq[String] = {
      val taken = lines.asScala.toSeq
      lines.clear()
      taken
    }
  }

  /** @param reply 行き先の住人の返事です
    * @param tls 家と行き先の、相互 TLS の設定です
    */
  def between(reply: String => Option[String], tls: Option[(Tls, Tls)] = None)(
      body: (Outing.Home, Place, Screens, Baseware) => Unit
  ): Unit = {
    Logger.getLogger("").setLevel(Level.OFF)
    val home = Place("home", "127.0.0.1", Outing.freePort, secure = tls.isDefined)
    val away = Place("away", "127.0.0.1", Outing.freePort, secure = tls.isDefined)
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
              Outing.away(away, home, bridge(far), tls.map(_._2)) *> ZIO.attemptBlocking({
                Using.resource(Outing.home(home, Seq(away), bridge(near), tls.map(_._1)))(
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

  def goOut(home: Outing.Home, away: Place): String =
    Await.result(home.goOut(away), 40.seconds)
}
