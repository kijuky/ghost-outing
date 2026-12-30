package outing

import io.github.kijuky.jade.common.acl.AclCodec
import io.github.kijuky.jade.common.model.AclMessage
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.Performative
import io.github.kijuky.jade.zio.ZioAgent
import jade.core.Agent
import jade.core.behaviours.CyclicBehaviour
import jade.lang.acl.ACLMessage
import jade.lang.acl.StringACLCodec
import zio.ZIO

import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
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

/** 家の戸口です。`ghost` にお出かけを頼み、帰ったときの報告を待ちます。頼めるのは、一度に 1 つです。 */
final class Door(ghost: AgentId) extends Agent {
  private val waiting = AtomicReference(Promise[String]())
  private val ready = CountDownLatch(1)

  override def setup(): Unit = {
    addBehaviour(new CyclicBehaviour {
      override def action(): Unit =
        Option(receive()).fold(block())(received => {
          waiting.get().trySuccess(received.getContent)
        })
    })
    ready.countDown()
  }

  def ask(request: String): Future[String] = {
    ready.await()
    val back = Promise[String]()
    waiting.set(back)
    send(
      JadeMessages.write(AclMessage(Performative.Request, Seq(ghost), request))
    )
    back.future
  }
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
