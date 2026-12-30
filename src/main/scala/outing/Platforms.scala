package outing

import io.github.kijuky.jade.common.acl.AclCodec
import io.github.kijuky.jade.common.model.AclMessage
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.ConversationId
import io.github.kijuky.jade.common.model.Performative
import io.github.kijuky.jade.zio.ZioAgent
import jade.core.Agent
import jade.core.Profile
import jade.core.behaviours.CyclicBehaviour
import jade.lang.acl.ACLMessage
import jade.lang.acl.StringACLCodec
import jade.mtp.InChannel
import jade.mtp.TransportAddress
import jade.mtp.http.MessageTransportProtocol
import zio.ZIO

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import scala.collection.concurrent.TrieMap
import scala.concurrent.Future
import scala.concurrent.Promise

/** jade-on-zio の橋渡しエージェントです。 */
object ZioBridge {
  def apply(bridge: Bridge): ZioAgent =
    ZioAgent(context => {
      context.receive
        .flatMap(message => {
          ZIO.attemptBlocking(bridge.answer(context.id, message))
        })
        .flatMap(ZIO.foreachDiscard(_)(context.send))
        .forever
    })
}

/** オリジナルの JADE の橋渡しエージェントです。 */
final class JadeBridge(bridge: Bridge) extends Agent {
  override def setup(): Unit = {
    addBehaviour(new CyclicBehaviour {
      override def action(): Unit =
        Option(receive()).fold(block())(received => {
          for {
            message <- JadeMessages.read(received)
            answer <- bridge.answer(AgentId(getName), message)
          } send(JadeMessages.write(answer))
        })
    })
  }
}

/** 家の戸口です。JADE の外から、ゴーストに頼みごとをします。 */
final class Door extends Agent {
  private val waiting = TrieMap.empty[String, Promise[String]]
  private val ready = CountDownLatch(1)

  override def setup(): Unit = {
    addBehaviour(new CyclicBehaviour {
      override def action(): Unit =
        Option(receive()).fold(block())(received => {
          Option(received.getConversationId)
            .flatMap(waiting.remove)
            .foreach(_.trySuccess(Option(received.getContent).getOrElse("")))
        })
    })
    ready.countDown()
  }

  /** `ghost` に頼みます。返るのは、答えの内容です。答えが来なければ、いつまでも終わりません。 */
  def ask(ghost: AgentId, request: String, speaker: String): Future[String] = {
    ready.await()
    val conversation = UUID.randomUUID.toString
    val answer = Promise[String]()
    waiting.put(conversation, answer)
    send(
      JadeMessages.write(
        AclMessage(Performative.Request, Seq(ghost), request).copy(
          conversationId = ConversationId(conversation),
          userParameters =
            Map(Bridge.GhostName -> speaker).filter((_, name) => name.nonEmpty)
        )
      )
    )
    answer.future
  }
}

/** JADE の HTTP の MTP です。名乗るアドレスとは別のアドレスで待ち受けられます。
  *
  * JADE は、名乗るホスト名のアドレスで待ち受けます。コンテナーの中には外から届くアドレスが無いので、そのままでは起動できません。
  */
class PublishedHttp extends MessageTransportProtocol {
  private var listening = Option.empty[TransportAddress]

  override def activate(
      dispatcher: InChannel.Dispatcher,
      published: TransportAddress,
      profile: Profile
  ): Unit = {
    val at = strToAddr(profile.getParameter(PublishedHttp.Listen, addrToStr(published)))
    super.activate(dispatcher, at, profile)
    listening = Some(at)
  }

  override def deactivate(published: TransportAddress): Unit = {
    listening.foreach(super.deactivate)
    listening = None
  }
}

object PublishedHttp {

  /** 待ち受けるアドレスを書く、JADE の起動の設定です。 */
  val Listen = "outing_listen"
}

/** JADE のメッセージを、FIPA の文字列表現を通して読み書きします。 */
private object JadeMessages {
  private val charset = StandardCharsets.UTF_8

  def read(message: ACLMessage): Option[AclMessage] =
    AclCodec
      .decode(
        String(StringACLCodec().encode(message, charset.name), charset)
      )
      .toOption

  def write(message: AclMessage): ACLMessage =
    StringACLCodec()
      .decode(AclCodec.encode(message).getBytes(charset), charset.name)
}
