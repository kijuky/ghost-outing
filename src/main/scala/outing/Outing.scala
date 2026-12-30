package outing

import io.github.kijuky.jade.common.Endpoint
import io.github.kijuky.jade.common.Host
import io.github.kijuky.jade.common.Port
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
import scala.util.Using

/** プラットフォームの名前と、外から届くホスト名、ポートです。 */
final case class Place(name: String, host: String, port: Int) {
  val address: String = s"http://$host:$port/acc"
  val platform: PlatformName = PlatformName(name)

  /** ここに居る `local` の、agent-identifier の式です。 */
  def written(local: String): String =
    s"(agent-identifier :name $local@$name :addresses (sequence $address))"
}

/** お出かけするゴーストと、その受け入れの決まりです。 */
object Outing {
  private val Dock = LocalName("wasm-dock")
  private val Ghost = "soramame"
  private val DoorName = "door"

  private val bytes: ByteVector =
    Using.resource(getClass.getResourceAsStream("/ghost.wasm"))(stream => {
      ByteVector.view(stream.readAllBytes())
    })

  // 話せるのは、その場の橋渡し役と、家の door だけです。どこへでも送れる権限は、宣言もしません
  private def permissions(own: Place, others: Seq[Place]): Seq[Permission] =
    Permission.send(s"${Bridge.Name}@${own.name}") +:
      others.map(other => Permission.move(s"$Dock@${other.name}"))

  private def code(home: Place, away: Seq[Place]): AgentCode = {
    val everywhere =
      permissions(home, away) ++ away.flatMap(permissions(_, Seq(home))) :+
        Permission.send(s"$DoorName@${home.name}")
    AgentCode("outing.Soramame", "1", bytes, everywhere.map(Need.optional))
  }

  /** `others` から来る、このモジュールだけを受け入れます。 */
  private def host(own: Place, others: Seq[Place], more: Permission*): WasmHost = {
    val admission =
      others.foldLeft(Admission.none)((rules, other) => {
        rules.allow(
          other.platform,
          code(own, others).kind.hash,
          (permissions(own, others) ++ more)*
        )
      })
    val made =
      WasmHost(EndiveRuntime, admission, Limits.standard)(using
        Clock.systemUTC()
      )
    others.foreach(other => {
      made.locate(other.platform, TransportAddress(other.address))
    })
    made
  }

  /** ゴーストの家です。オリジナルの JADE の上に作ります。 */
  def home(own: Place, away: Seq[Place], bridge: Bridge): Home = {
    val wasm = host(own, away, Permission.send(s"$DoorName@${own.name}"))
    val container = startJade(own)
    container.acceptNewAgent(Dock, WasmDock(wasm)).start()
    container.acceptNewAgent(Bridge.Name, JadeBridge(bridge)).start()
    val ghost = WasmAgent(wasm, code(own, away))
    ghost.setArguments(Array(own.written(Dock)))
    container.acceptNewAgent(Ghost, ghost).start()
    val door = Door(AgentId(s"$Ghost@${own.name}"))
    container.acceptNewAgent(DoorName, door).start()
    Home(container, door)
  }

  /** 行き先です。jade-on-zio の上に作ります。 */
  def away(
      own: Place,
      home: Place,
      bridge: Bridge
  ): ZIO[Scope, Throwable, ZioPlatform] =
    for {
      platform <-
        ZioPlatform.start(own.platform, Endpoint(Host(own.host), Port(own.port)))
      _ <- platform.spawn(Dock, WasmAgents.dock(platform, host(own, Seq(home))))
      _ <- platform.spawn(Bridge.Name, ZioBridge(bridge))
    } yield platform

  /** 動いているゴーストの家です。 */
  final class Home private[Outing] (container: AgentContainer, door: Door)
      extends AutoCloseable {

    /** ゴーストを `to` へ送り出します。帰ったときの報告を返します。 */
    def goOut(to: Place): Future[String] =
      door.ask(s"go ${to.written(Dock)}")

    /** 帰れずに残っているゴーストに、もう一度帰るよう頼みます。 */
    def comeBack(): Future[String] =
      door.ask("come-back")

    override def close(): Unit = container.getPlatformController.kill()
  }

  private def startJade(own: Place): AgentContainer = {
    val profile = ProfileImpl(true)
    Seq(
      Profile.MAIN_HOST -> "127.0.0.1",
      Profile.LOCAL_HOST -> "127.0.0.1",
      // コンテナーを増やさないので、JADE の中のポートは空いているものを使います
      Profile.MAIN_PORT -> freePort.toString,
      Profile.PLATFORM_ID -> own.name,
      Profile.FILE_DIR -> s"${Files.createTempDirectory("ghost-outing")}/",
      Profile.MTPS -> s"jade.mtp.http.MessageTransportProtocol(${own.address})"
    ).foreach((name, value) => profile.setParameter(name, value))
    val runtime = JadeRuntime.instance()
    runtime.setCloseVM(false)
    Option(runtime.createMainContainer(profile))
      .getOrElse(sys.error(s"cannot start JADE at ${own.address}"))
  }

  def freePort: Int =
    Using.resource(ServerSocket(0))(_.getLocalPort)
}
