package outing

import scala.annotation.tailrec
import scala.util.Failure
import scala.util.Success

/** ゴーストが話す場所です。橋渡しエージェントは、これを差し替えて使います。
  *
  * デスクトップは [[SstpStage]]、Zulip と Discord は [[ChatStage]] です。失敗は、短い理由で返します。
  */
trait Stage {

  /** `name` のゴーストの台詞を出します。読み終わるころに返ります。
    *
    * @param agent ゴーストのエージェントの名前です。相手のプラットフォームが付けたものなので、自称できません
    * @param script 許可したタグだけの、さくらスクリプトです
    */
  def speak(name: String, agent: String, script: String): Either[String, Unit]

  /** そこに居るだれかに話しかけ、返事を待ちます。 */
  def talk(name: String, sentence: String): Either[String, Spoken]
}

/** 話しかけた相手の名前と、返事のスクリプトです。返事が無ければ、空です。まだ調べていないので、使う側でタグを落とします。 */
final case class Spoken(host: String, script: String)

/** SSTP で話す、このマシンのベースウェアです。
  *
  * @param body 体を貸すゴーストの名前です。無ければ、ベースウェアに任せます
  * @param resident 話し相手になるゴーストの名前です。無ければ、ベースウェアに任せます
  * @param pause 台詞の長さから、読み終わるまで待つ時間（ミリ秒）を決めます
  */
final class SstpStage(
    sstp: Sstp,
    body: Option[String],
    resident: Option[String],
    pause: String => Long
) extends Stage {

  override def speak(
      name: String,
      agent: String,
      script: String
  ): Either[String, Unit] = {
    // 体を借りても、だれの言葉か分かるように、名前を先に出します
    val shown =
      script.replaceFirst("""^((?:\\[01hu]|\\s\[\d+\])*)""", s"$$1【$name】")
    exchange(SstpRequest.send(s"$name ($agent)", shown, body), tries = 3)
      .map(_ => Thread.sleep(pause(shown)))
  }

  override def talk(name: String, sentence: String): Either[String, Spoken] =
    exchange(SstpRequest.communicate(name, sentence, resident), tries = 3)
      .map(response => {
        // 返事の無いベースウェアやゴーストもあります
        val script = response.headers.getOrElse("script", "")
        Thread.sleep(pause(script))
        Spoken(resident.getOrElse(residentName), script)
      })

  private def residentName: String =
    exchange(SstpRequest.name, tries = 1).toOption
      // 名前は本文に書かれますが、Data ヘッダーに書くベースウェアもあります。\0 側だけを使います
      .flatMap(response => {
        (response.body.linesIterator ++ response.headers.get("data"))
          .find(!_.isBlank)
      })
      .fold("")(_.takeWhile(_ != ','))

  /** ほかの台詞の途中 (409) なら、少し待って送り直します。 */
  @tailrec
  private def exchange(
      request: SstpRequest,
      tries: Int
  ): Either[String, SstpResponse] =
    sstp.exchange(request) match {
      case Success(response) if response.isSuccess => Right(response)
      case Success(response) if response.status == 409 && tries > 1 =>
        Thread.sleep(pause(""))
        exchange(request, tries - 1)
      case Success(response) => Left(s"sstp ${response.status}")
      case Failure(problem)  => Left(s"sstp ${problem.getClass.getSimpleName}")
    }
}

object SstpStage {

  /** 1 文字 80 ミリ秒と、台詞の中の待ち時間と、読み終わりの 1.5 秒です。 */
  def reading(script: String): Long =
    1500L + SakuraScript.words(script).length * 80 +
      SakuraScript.waiting(script)
}
