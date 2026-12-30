package outing

import io.github.kijuky.jade.common.model.AclMessage
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.LocalName
import io.github.kijuky.jade.common.model.Performative

/** 橋渡しエージェントの、プラットフォームの種類によらない部分です。[[JadeBridge]] と [[ZioBridge]] が使います。
  *
  *   - `request` は、`:content` のスクリプトを、`stage` で話します
  *   - `inform` は、`:content` の言葉でそこに居るだれかに話しかけ、返事の言葉を `inform` で返します
  *
  * タグは、入るときも出るときも調べます。帰ったゴーストが話す言葉も、出した側と受けた側の 2 回調べたものになります。
  *
  * @param stage ゴーストが話す場所です
  * @param noticed ゴーストが家を出るときと帰ったときに預ける記憶を、話す前に受け取ります
  */
final class Bridge(stage: Stage, noticed: Handed => Unit = _ => ()) {

  /** `own` の橋渡しエージェントとして答えます。答えようのないメッセージは `None` です。 */
  def answer(own: AgentId, message: AclMessage): Option[AclMessage] =
    message.performative match {
      case Performative.Request | Performative.Inform =>
        val answer =
          if (!message.sender.exists(isNeighbor(own, _)))
            message.reply(Performative.Refuse, "not-here")
          else if (message.performative == Performative.Request) speak(message)
          else talk(message)
        Some(answer)
      case _ => None
    }

  /** 使ってよいのは、同じプラットフォームに居るエージェントだけです。よそのエージェントは、審査を受けて移ってきてから頼みます。 */
  private def isNeighbor(own: AgentId, sender: AgentId): Boolean =
    sender.platformName.exists(there => {
      own.platformName.exists(_.equalsIgnoreCase(there))
    })

  private def speak(message: AclMessage): AclMessage = {
    for {
      step <- message.userParameters.get("Ghost-Step")
      state <- message.userParameters.get("Ghost-State")
    } noticed(Handed(step, state))
    val said =
      for {
        script <-
          SakuraScript.speakable(message.content).toRight("nothing-to-say")
        _ <-
          stage.speak(nameOf(message), message.sender.fold("")(_.name), script)
      } yield message.reply(Performative.Inform)
    said.fold(message.reply(Performative.Failure, _), identity)
  }

  private def talk(message: AclMessage): AclMessage =
    stage.talk(nameOf(message), SakuraScript.words(message.content)) match {
      case Right(spoken) =>
        message
          .reply(Performative.Inform, SakuraScript.words(spoken.script))
          .copy(userParameters =
            Map(Bridge.GhostName -> SakuraScript.name(spoken.host))
          )
      case Left(problem) => message.reply(Performative.Failure, problem)
    }

  private def nameOf(message: AclMessage): String =
    message.userParameters
      .get(Bridge.GhostName)
      .map(SakuraScript.name)
      .filter(_.nonEmpty)
      .getOrElse("だれか")
}

/** ゴーストが預けた記憶です。`step` は、出かけるときが `leaving`、帰ったときが `back` です。`state` は 16 進数です。 */
final case class Handed(step: String, state: String)

object Bridge {
  val Name: LocalName = LocalName("bridge")

  /** ゴーストの名前を運ぶ、ACL のユーザー定義の項目です。`:X-Ghost-Name` と書かれます。 */
  val GhostName = "Ghost-Name"
}
