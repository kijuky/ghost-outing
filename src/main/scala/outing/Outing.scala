package outing

import io.github.kijuky.jade.common.Endpoint
import io.github.kijuky.jade.common.Host
import io.github.kijuky.jade.common.Port
import io.github.kijuky.jade.common.Security
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.LocalName
import io.github.kijuky.jade.common.model.PlatformName
import io.github.kijuky.jade.common.model.TransportAddress
import io.github.kijuky.jade.wasm.WasmAgent
import io.github.kijuky.jade.wasm.WasmDock
import io.github.kijuky.jade.wasm.common.Admission
import io.github.kijuky.jade.wasm.common.AgentCode
import io.github.kijuky.jade.wasm.common.Limits
import io.github.kijuky.jade.wasm.common.Need
import io.github.kijuky.jade.wasm.common.Permission
import io.github.kijuky.jade.wasm.common.WasmHost
import io.github.kijuky.jade.wasm.common.runtime.EndiveRuntime
import io.github.kijuky.jade.zio.ZioPlatform
import io.github.kijuky.jade.zio.wasm.WasmAgents
import jade.core.Profile
import jade.core.ProfileImpl
import jade.core.Runtime as JadeRuntime
import jade.wrapper.AgentContainer
import scodec.bits.ByteVector
import zio.Scope
import zio.ZIO

import java.net.ServerSocket
import java.nio.file.Files
import java.time.Clock
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

/** プラットフォームの名前と、外から届くホスト名とポートです。
  *
  * @param listen 待ち受けるホスト名とポートです。コンテナーの中のように、名乗るアドレスと違うときに書きます
  * @param secure HTTPS かどうかです
  */
final case class Place(
    name: String,
    host: String,
    port: Int,
    listen: Option[(String, Int)] = None,
    secure: Boolean = false
) {
  val scheme: String = if (secure) "https" else "http"
  val address: String = s"$scheme://$host:$port/acc"
  val platform: PlatformName = PlatformName(name)

  def agent(local: String): AgentId =
    AgentId(s"$local@$name", Seq(TransportAddress(address)))

  /** ここに居る `local` の、agent-identifier の式です。 */
  def written(local: String): String =
    s"(agent-identifier :name $local@$name :addresses (sequence $address))"
}

/** お出かけするゴーストと、その受け入れの決まりです。 */
object Outing {
  private val Dock = LocalName("wasm-dock")
  private val Ghost = "soramame"
  private val DoorName = "door"

  // 出た後に元の名前へ届いたものを転送する時間です。長いと、その間は名前が空かず、家を起動し直したゴーストが、また来られません。
  // ここでは、ゴーストが答えを待っている間は移動しないので、短くてかまいません
  private val limits = Limits.standard.copy(forwarding = 3.seconds)

  private val bytes: ByteVector =
    Using.resource(getClass.getResourceAsStream("/ghost.wasm"))(stream => {
      ByteVector.view(stream.readAllBytes())
    })

  // 話せるのは、その場の橋渡し役と、家の door だけです。どこへでも送れる権限は、宣言もしません
  private def permissions(
      own: Place,
      others: Seq[Place],
      home: Place
  ): Seq[Permission] =
    Seq(s"${Bridge.Name}@${own.name}", s"$DoorName@${home.name}")
      .map(Permission.send) ++
      others.map(other => Permission.move(s"$Dock@${other.name}"))

  private def code(home: Place, away: Seq[Place]): AgentCode = {
    val everywhere =
      (permissions(home, away, home) ++
        away.flatMap(permissions(_, Seq(home), home))).distinct
    AgentCode("outing.Soramame", "1", bytes, everywhere.map(Need.optional))
  }

  /** `others` から来る、このモジュールだけを受け入れます。 */
  private def host(own: Place, others: Seq[Place], home: Place): WasmHost = {
    val admission =
      others.foldLeft(Admission.none)((rules, other) => {
        rules.allow(
          other.platform,
          code(own, others).kind.hash,
          permissions(own, others, home)*
        )
      })
    val made =
      WasmHost(EndiveRuntime, admission, limits)(using Clock.systemUTC())
    others.foreach(other => {
      made.locate(other.platform, TransportAddress(other.address))
    })
    made
  }

  // 片方だけが HTTPS だと、行ったきり帰れません
  private def requireSame(own: Place, others: Seq[Place], tls: Option[Tls]): Unit =
    (own +: others)
      .find(_.secure != tls.isDefined)
      .foreach(odd => {
        sys.error(
          if (tls.isDefined) s"--tls を付けるときは、${odd.address} も https で書いてください"
          else s"${odd.address} とつなぐには、--tls が要ります"
        )
      })

  /** ゴーストの家です。オリジナルの JADE の上に作ります。ゴーストは、[[Home.live]] で住み始めます。 */
  def home(
      own: Place,
      away: Seq[Place],
      bridge: Bridge,
      tls: Option[Tls] = None
  ): Home = {
    requireSame(own, away, tls)
    val container = startJade(own, tls)
    val wasm = host(own, away, own)
    container.acceptNewAgent(Dock, WasmDock(wasm)).start()
    container.acceptNewAgent(Bridge.Name, JadeBridge(bridge)).start()
    val door = Door()
    container.acceptNewAgent(DoorName, door).start()
    Home(own, container, door, () => WasmAgent(wasm, code(own, away)))
  }

  /** 行き先です。jade-on-zio の上に作ります。 */
  def away(
      own: Place,
      home: Place,
      bridge: Bridge,
      tls: Option[Tls] = None
  ): ZIO[Scope, Throwable, ZioPlatform] =
    for {
      _ <- ZIO.attempt(requireSame(own, Seq(home), tls))
      platform <-
        ZioPlatform.start(
          own.platform,
          Endpoint(Host(own.host), Port(own.port)),
          tls.fold(Security.none)(_.zio)
        )
      _ <-
        platform.spawn(Dock, WasmAgents.dock(platform, host(own, Seq(home), home)))
      _ <- platform.spawn(Bridge.Name, ZioBridge(bridge))
    } yield platform

  /** 動いているゴーストの家です。 */
  final class Home private[Outing] (
      own: Place,
      container: AgentContainer,
      door: Door,
      ghost: () => WasmAgent
  ) extends AutoCloseable {
    val port: Int = own.port

    /** ゴーストが住み始めます。`state` は、前に預けた記憶です。
      *
      * 前に居たゴーストの、転送だけをするエージェントが残っていれば、終わらせます。
      */
    def live(state: Option[String]): Unit = {
      val fresh = ghost()
      fresh.setArguments((own.written(Dock) +: state.toSeq).toArray)
      Try(container.getAgent(Ghost)).foreach(before => {
        before.kill()
        // 終わりは非同期なので、名前が空くまで待ちます
        Iterator
          .continually(Try(container.getAgent(Ghost)).isSuccess)
          .take(100)
          .takeWhile(identity)
          .foreach(_ => Thread.sleep(50))
      })
      container.acceptNewAgent(Ghost, fresh).start()
    }

    /** ゴーストを `to` へ送り出します。帰ったときの報告を返します。 */
    def goOut(to: Place): Future[String] =
      door.ask(AgentId(s"$Ghost@${own.name}"), s"go ${to.written(Dock)}", "")

    /** 家に居るゴーストと話します。返るのは、さくらスクリプトです。 */
    def chat(speaker: String, words: String): Future[String] =
      door.ask(AgentId(s"$Ghost@${own.name}"), s"chat $words", speaker)

    /** `from` に残っているゴーストに、帰るよう頼みます。そこに居れば `coming` を返します。 */
    def comeBack(from: Place): Future[String] =
      door.ask(from.agent(Ghost), "come-back", "")

    override def close(): Unit = container.getPlatformController.kill()
  }

  private def startJade(own: Place, tls: Option[Tls]): AgentContainer = {
    val (host, port) = own.listen.getOrElse(own.host -> own.port)
    val profile = ProfileImpl(true)
    val basic = Seq(
      Profile.MAIN_HOST -> "127.0.0.1",
      Profile.LOCAL_HOST -> "127.0.0.1",
      // コンテナーを増やさないので、JADE の中のポートは空いているものを使います
      Profile.MAIN_PORT -> freePort.toString,
      Profile.PLATFORM_ID -> own.name,
      Profile.FILE_DIR -> s"${Files.createTempDirectory("ghost-outing")}/",
      Profile.MTPS -> s"${classOf[PublishedHttp].getName}(${own.address})",
      PublishedHttp.Listen -> s"${own.scheme}://$host:$port/acc"
    )
    (basic ++ tls.toSeq.flatMap(_.jade)).foreach((name, value) => profile.setParameter(name, value))
    val runtime = JadeRuntime.instance()
    runtime.setCloseVM(false)
    Option(runtime.createMainContainer(profile))
      .getOrElse(sys.error(s"cannot start JADE at ${own.address}"))
  }

  def freePort: Int =
    Using.resource(ServerSocket(0))(_.getLocalPort)
}
