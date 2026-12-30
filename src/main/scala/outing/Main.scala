package outing

import zio.ZIO

import java.net.InetAddress
import java.util.logging.Level
import java.util.logging.Logger
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

/** `outing demo`、`outing home`、`outing away`、`outing baseware` の入口です。使い方は README.md にあります。 */
object Main {
  private val Usage =
    """使い方:
      |  outing demo
      |      1 つのプロセスで、家、行き先、模擬サーバー 2 つを動かします
      |  outing baseware [--port 9801] [--ghost カンテラ]
      |      台詞を端末に表示する、SSTP の模擬サーバーです
      |  outing away --home home=http://<家のホスト>:7801/acc [--host 127.0.0.1] [--port 7802] [--name away]
      |  outing home --away away=http://<行き先のホスト>:7802/acc [--host 127.0.0.1] [--port 7801] [--name home]
      |      共通: [--sstp 9801] [--body <体を貸すゴースト>] [--resident <話し相手のゴースト>]""".stripMargin

  def main(arguments: Array[String]): Unit = {
    // JADE の起動のログで台詞が埋もれないように、警告だけにします
    Logger.getLogger("").setLevel(Level.WARNING)
    arguments.toList match {
      case "demo" :: Nil         => demo()
      case "baseware" :: options => baseware(Options.read(options))
      case "away" :: options     => away(Options.read(options))
      case "home" :: options     => home(Options.read(options))
      case _                     => println(Usage)
    }
  }

  private def demo(): Unit = {
    val ownHome = Place("home", "127.0.0.1", Outing.freePort)
    val ownAway = Place("away", "127.0.0.1", Outing.freePort)
    val shown: String => String => Unit =
      place => line => println(s"[$place] $line")
    Using.Manager(use => {
      val near =
        use(Baseware.start(0, "ツムギ", Baseware.keeper, shown("家    ")))
      val far =
        use(Baseware.start(0, "カンテラ", Baseware.lantern, shown("行き先")))
      running(
        Outing.away(ownAway, ownHome, Bridge(Sstp.local(far.port), None, None, _ => 600))
      )({
        val house =
          use(
            Outing.home(
              ownHome,
              Seq(ownAway),
              Bridge(Sstp.local(near.port), None, None, _ => 600)
            )
          )
        (1 to 2).foreach(time => {
          println(s"--- $time 回目のお出かけ")
          println(Await.result(house.goOut(ownAway), 2.minutes))
        })
      })
    }).get
    System.exit(0)
  }

  private def baseware(options: Options): Unit = {
    val ghost = options.text("ghost", "カンテラ")
    val port = options.number("port", 9801)
    Baseware.start(port, ghost, Baseware.lantern, println)
    println(s"$ghost が 127.0.0.1:$port で待っています。Ctrl+C で終わります")
    Thread.currentThread.join()
  }

  private def away(options: Options): Unit = {
    val own = options.own("away", 7802)
    running(Outing.away(own, options.place("home"), options.bridge))({
      println(s"${own.name} は ${own.address} で待っています。Ctrl+C で終わります")
      Thread.currentThread.join()
    })
  }

  private def home(options: Options): Unit = {
    val own = options.own("home", 7801)
    val target = options.place("away")
    Using.resource(Outing.home(own, Seq(target), options.bridge))(house => {
      println(s"${own.name} は ${own.address} で待っています")
      println(s"Enter で ${target.name} へお出かけ、b で帰り直し、q で終わります")
      Iterator
        .continually(Console.in.readLine())
        .takeWhile(line => Option(line).exists(_.trim != "q"))
        .foreach(line => {
          val back =
            if (line.trim == "b") house.comeBack() else house.goOut(target)
          println(
            Try(Await.result(back, 3.minutes))
              .getOrElse("まだ帰っていません。b で、もう一度帰るよう頼めます")
          )
        })
    })
    System.exit(0)
  }

  /** `platform` を動かしている間に、`body` を実行します。 */
  private def running(
      platform: ZIO[zio.Scope, Throwable, Any]
  )(body: => Unit): Unit =
    zio.Unsafe.unsafe(unsafe ?=> {
      zio.Runtime.default.unsafe
        .run(ZIO.scoped(platform *> ZIO.attemptBlocking(body)))
        .getOrThrowFiberFailure()
    })
}

/** `--名前 値` の並びです。 */
private final class Options(values: Map[String, String]) {
  def text(name: String, default: String): String =
    values.getOrElse(name, default)

  def number(name: String, default: Int): Int =
    values.get(name).fold(default)(_.toInt)

  def own(name: String, port: Int): Place =
    Place(
      text("name", name),
      text("host", InetAddress.getLoopbackAddress.getHostAddress),
      number("port", port)
    )

  /** `名前=http://ホスト:ポート/acc` です。 */
  def place(name: String): Place =
    values.get(name) match {
      case Some(Options.Address(platform, host, port)) =>
        Place(platform, host, port.toInt)
      case _ => sys.error(s"--$name <名前>=http://<ホスト>:<ポート>/acc が要ります")
    }

  def bridge: Bridge =
    Bridge(
      Sstp.local(number("sstp", 9801)),
      values.get("body"),
      values.get("resident"),
      Bridge.reading
    )
}

private object Options {
  private val Address = """([^=]+)=http://([^:/]+):(\d+)/acc""".r

  def read(arguments: List[String]): Options =
    Options(
      arguments
        .grouped(2)
        .collect { case List(s"--$name", value) => name -> value }
        .toMap
    )
}
