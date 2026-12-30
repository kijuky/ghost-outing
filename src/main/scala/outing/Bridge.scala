package outing

import io.github.kijuky.jade.common.model.AclMessage
import io.github.kijuky.jade.common.model.AgentId
import io.github.kijuky.jade.common.model.LocalName
import io.github.kijuky.jade.common.model.Performative

import scala.annotation.tailrec
import scala.util.Failure
import scala.util.Success

/** ACL と SSTP の橋渡しです。プラットフォームの種類によらない部分で、[[JadeBridge]] と [[ZioBridge]] が使います。
  *
  *   - `request` は SEND です。`:content` のスクリプトを、ベースウェアのゴーストの体で話します
  *   - `inform` は COMMUNICATE です。`:content` の言葉を住人に話しかけ、返事の言葉を `inform` で返します
  *
  * タグは、入るときも出るときも調べます。帰ったゴーストが話す言葉も、出した側と受けた側の 2 回調べたものになります。
  *
  * @param body 体を貸すゴーストの名前です。無ければ、ベースウェアに任せます
  * @param resident 話し相手になるゴーストの名前です。無ければ、ベースウェアに任せます
  * @param pause 台詞の長さから、読み終わるまで待つ時間（ミリ秒）を決めます
  */
final class Bridge(
    sstp: Sstp,
    body: Option[String],
    resident: Option[String],
    pause: String => Long
) {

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

  private def speak(message: AclMessage): AclMessage =
    SakuraScript.speakable(message.content) match {
      case Some(script) =>
        val name = nameOf(message)
        // 体を借りても、だれの言葉か分かるように、名前を先に出します
        val shown = script.replaceFirst(
          """^((?:\\[01hu]|\\s\[\d+\])*)""",
          s"$$1【$name】"
        )
        val sender = s"$name (${message.sender.fold("")(_.name)})"
        exchange(message, SstpRequest.send(sender, shown, body))(_ => {
          Thread.sleep(pause(shown))
          message.reply(Performative.Inform)
        })
      case None => message.reply(Performative.Refuse, "nothing-to-say")
    }

  private def talk(message: AclMessage): AclMessage = {
    val sentence = SakuraScript.words(message.content)
    val request =
      SstpRequest.communicate(nameOf(message), sentence, resident)
    exchange(message, request)(response => {
      val script = response.headers.getOrElse("script", "")
      Thread.sleep(pause(script))
      // 返事の無いベースウェアやゴーストもあります。そのときは、言葉が空です
      message
        .reply(Performative.Inform, SakuraScript.words(script))
        .copy(userParameters = Map(Bridge.GhostName -> residentName))
    })
  }

  private def residentName: String =
    resident.getOrElse({
      sstp
        .exchange(SstpRequest.name)
        .toOption
        .filter(_.isSuccess)
        // 名前は本文に書かれますが、Data ヘッダーに書くベースウェアもあります。\0 側だけを使います
        .flatMap(response => {
          (response.body.linesIterator ++ response.headers.get("data"))
            .find(!_.isBlank)
        })
        .fold("")(names => SakuraScript.name(names.takeWhile(_ != ',')))
    })

  private def nameOf(message: AclMessage): String =
    message.userParameters
      .get(Bridge.GhostName)
      .map(SakuraScript.name)
      .filter(_.nonEmpty)
      .getOrElse("だれか")

  private def exchange(message: AclMessage, request: SstpRequest)(
      done: SstpResponse => AclMessage
  ): AclMessage =
    exchange(request, tries = 3) match {
      case Success(response) if response.isSuccess => done(response)
      case Success(response)                       =>
        message.reply(Performative.Failure, s"sstp ${response.status}")
      case Failure(problem) =>
        message.reply(Performative.Failure, s"sstp ${problem.getClass.getSimpleName}")
    }

  /** ほかの台詞の途中 (409) なら、少し待って送り直します。 */
  @tailrec
  private def exchange(
      request: SstpRequest,
      tries: Int
  ): scala.util.Try[SstpResponse] =
    sstp.exchange(request) match {
      case Success(response) if response.status == 409 && tries > 1 =>
        Thread.sleep(pause(""))
        exchange(request, tries - 1)
      case result => result
    }
}

object Bridge {
  val Name: LocalName = LocalName("sstp-bridge")

  /** ゴーストの名前を運ぶ、ACL のユーザー定義の項目です。`:X-Ghost-Name` と書かれます。 */
  val GhostName = "Ghost-Name"

  /** 1 文字 80 ミリ秒と、台詞の中の待ち時間と、読み終わりの 1.5 秒です。 */
  def reading(script: String): Long =
    1500L + SakuraScript.words(script).length * 80 +
      SakuraScript.waiting(script)
}
