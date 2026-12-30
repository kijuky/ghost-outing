package outing

import zio.ZIO

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

/** `outing demo`、`outing home`、`outing away`、`outing baseware`、`outing certificate` の入口です。使い方は README.md にあります。 */
object Main {
  private val Usage =
    """使い方:
      |  outing demo
      |      1 つのプロセスで、家、行き先、模擬サーバー 2 つを動かします
      |  outing baseware [--port 9801] [--ghost カンテラ]
      |      台詞を端末に表示する、SSTP の模擬サーバーです
      |  outing certificate --tls <フォルダー> [--name home]
      |      相互 TLS の鍵と証明書を作ります
      |  outing away --home home=http://<家のホスト>:7801/acc [--host 127.0.0.1] [--port 7802] [--name away]
      |  outing home --away away=http://<行き先のホスト>:7802/acc [--host 127.0.0.1] [--port 7801] [--name home]
      |      [--listen 0.0.0.0:7801] [--diary <記憶を書いておくファイル>] [--every <ひとりで出かける間隔（分）>]
      |      home と away に --tls <フォルダー> を付けると、相互 TLS でつなぎます。相手のアドレスは https:// で書きます
      |  home と away で共通の、話す場所:
      |      SSTP:    [--sstp 9801] [--body <体を貸すゴースト>] [--resident <話し相手のゴースト>]
      |      Zulip:   --chat zulip --zulip-site https://... --zulip-email ... --zulip-key-file <ファイル>
      |      Discord: --chat discord --discord-token-file <ファイル> [--discord-hear all]
      |      チャット: [--place <だれにも言われていないときに書く場所>]
      |設定は、OUTING_ZULIP_SITE のような環境変数でも渡せます""".stripMargin

  def main(arguments: Array[String]): Unit = {
    // JADE の起動のログで台詞が埋もれないように、警告だけにします
    Logger.getLogger("").setLevel(Level.WARNING)
    arguments.toList match {
      case "demo" :: Nil            => demo()
      case "baseware" :: options    => baseware(Options.read(options))
      case "certificate" :: options => certificate(Options.read(options))
      case "away" :: options        => away(Options.read(options))
      case "home" :: options        => home(Options.read(options))
      case _                        => println(Usage)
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
        Outing.away(ownAway, ownHome, Bridge(SstpStage(Sstp.local(far.port), None, None, _ => 600)))
      )({
        val house =
          use(
            Outing.home(
              ownHome,
              Seq(ownAway),
              Bridge(SstpStage(Sstp.local(near.port), None, None, _ => 600))
            )
          )
        house.live(None)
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

  private def certificate(options: Options): Unit = {
    val folder = options.folder("tls")
    val (made, fingerprint) = Tls.create(folder, options.text("name", "home"))
    println(s"$made を、相手の --tls のフォルダーの trusted に置いてください")
    println(s"SHA-256: $fingerprint")
  }

  private def away(options: Options): Unit = {
    val own = options.own("away", 7802)
    val waiting = s"${own.name}は、${own.address} で待っています。Ctrl+C で終わります"
    options.chat match {
      case Some(chat) =>
        val stage =
          ChatStage(chat, () => options.get("place"), "", 2.minutes)
        running(Outing.away(own, options.place("home"), Bridge(stage), options.tls))({
          println(waiting)
          // ゴーストが待っている返事のほかは、聞き流します
          chat.listen(heard => stage.answers(heard): Unit)
        })
      case None =>
        running(
          Outing.away(
            own,
            options.place("home"),
            Bridge(options.desktop),
            options.tls
          )
        )({
          println(waiting)
          Thread.currentThread.join()
        })
    }
  }

  private def home(options: Options): Unit = {
    val own = options.own("home", 7801)
    val diary = Diary(options.get("diary").map(Path.of(_)))
    val targets = Seq(options.place("away"))
    options.chat match {
      case Some(chat) => dwell(options, own, diary, targets, chat)
      case None       =>
        val bridge = Bridge(options.desktop, diary.keep)
        Using.resource(Outing.home(own, targets, bridge, options.tls))(house => {
          println(s"${own.name}は、${own.address} で待っています")
          console(house, diary, targets.head)
        })
    }
    System.exit(0)
  }

  /** チャットに住みます。鍵が違うときだけ終わります。 */
  private def dwell(
      options: Options,
      own: Place,
      diary: Diary,
      targets: Seq[Place],
      chat: Chat
  ): Unit = {
    val stage =
      ChatStage(
        chat,
        () => diary.current.place.orElse(options.get("place")),
        Dwelling.Ghost,
        2.minutes
      )
    Using.resource(
      Outing.home(own, targets, Bridge(stage, diary.keep), options.tls)
    )(
      house => {
        val dwelling = Dwelling(house, chat, diary, targets)
        dwelling.start()
        println(s"${own.name}は、${own.address} で待っています")
        options.get("every").flatMap(_.toLongOption).filter(_ > 0).foreach(
          every => {
            Executors
              .newSingleThreadScheduledExecutor(Thread.ofVirtual.factory)
              .scheduleAtFixedRate(
                () => dwelling.goOutAlone(),
                every,
                every,
                TimeUnit.MINUTES
              )
          }
        )
        try
          // 返事を待つ間も、次の発言を受け取れるようにします
          chat.listen(heard => {
            Thread.ofVirtual.start(() => dwelling.hear(heard)): Unit
          })
        catch {
          case refused: Chat.Refused =>
            Console.err.println(refused.getMessage)
            // 直すまでは、何度つないでも同じです。Docker がすぐに起動し直しても、続けて試さないように待ちます
            Thread.sleep(10.minutes.toMillis)
            System.exit(78)
        }
      }
    )
  }

  private def console(
      house: Outing.Home,
      diary: Diary,
      target: Place
  ): Unit = {
    val entry = diary.current
    if (entry.away) println("前に出かけたままです。b で、帰るよう頼めます")
    else house.live(entry.state)
    println(s"Enter で${target.name}へお出かけ、b で帰り直し、q で終わります")
    Iterator
      .continually(Console.in.readLine())
      .takeWhile(line => Option(line).exists(_.trim != "q"))
      .foreach(line => {
        val (answer, patience) =
          if (line.trim == "b") house.comeBack(target) -> 10.seconds
          else house.goOut(target) -> 3.minutes
        println(
          Try(Await.result(answer, patience))
            .getOrElse("返事がありません。まだ帰っていなければ、b で、もう一度帰るよう頼めます")
        )
      })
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

/** `--名前 値` の並びです。無ければ、`OUTING_名前` の環境変数を読みます。空の値は、無いのと同じです。 */
private final class Options(values: Map[String, String]) {
  def get(name: String): Option[String] =
    values
      .get(name)
      .orElse(sys.env.get(s"OUTING_${name.toUpperCase.replace('-', '_')}"))
      .filter(_.nonEmpty)

  def text(name: String, default: String): String =
    get(name).getOrElse(default)

  def number(name: String, default: Int): Int =
    get(name).fold(default)(_.toInt)

  /** 鍵です。`name` に値を書くか、`name-file` に、値だけを書いたファイルを指定します。 */
  private def secret(name: String): String =
    get(name)
      .orElse(get(s"$name-file").map(file => Files.readString(Path.of(file)).trim))
      .filter(_.nonEmpty)
      .getOrElse(sys.error(s"--$name-file が要ります"))

  private def needed(name: String): String =
    get(name).getOrElse(sys.error(s"--$name が要ります"))

  def own(name: String, port: Int): Place = {
    val published = number("port", port)
    Place(
      text("name", name),
      text("host", "127.0.0.1"),
      published,
      get("listen").map({
        case s"$host:$port" => host -> port.toInt
        case host           => host -> published
      }),
      secure = get("tls").isDefined
    )
  }

  def folder(name: String): Path = Path.of(needed(name))

  /** 相互 TLS の設定です。`--tls` が無ければ、HTTP です。 */
  def tls: Option[Tls] = get("tls").map(found => Tls(Path.of(found)))

  /** `名前=http://ホスト:ポート/acc` です。相互 TLS なら `https` です。 */
  def place(name: String): Place =
    get(name) match {
      case Some(Options.Address(platform, scheme, host, port)) =>
        Place(platform, host, port.toInt, secure = scheme == "https")
      case _ => sys.error(s"--$name <名前>=http://<ホスト>:<ポート>/acc が要ります")
    }

  def desktop: Stage =
    SstpStage(
      Sstp.local(number("sstp", 9801)),
      get("body"),
      get("resident"),
      SstpStage.reading
    )

  def chat: Option[Chat] =
    get("chat").map({
      case "zulip" =>
        Zulip(needed("zulip-site"), needed("zulip-email"), secret("zulip-key"))
      case "discord" =>
        Discord(secret("discord-token"), get("discord-hear").contains("all"))
      case other => sys.error(s"--chat は zulip か discord です: $other")
    })
}

private object Options {
  private val Address = """([^=]+)=(https?)://([^:/]+):(\d+)/acc""".r

  def read(arguments: List[String]): Options =
    Options(
      arguments
        .grouped(2)
        .collect { case List(s"--$name", value) => name -> value }
        .toMap
    )
}
