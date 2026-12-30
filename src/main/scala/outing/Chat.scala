package outing

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/** チャットで届いた、人の発言です。
  *
  * @param place 返事を書く場所です。書き方は、[[Chat]] ごとに決めます
  */
final case class Heard(place: String, speaker: String, text: String)

/** Zulip や Discord のような、チャットへの接続です。どちらもこちらから接続するので、外に公開する URL は要りません。 */
trait Chat extends AutoCloseable {

  /** 自分あての、人の発言を受け取り続けます。切れたら、つなぎ直します。[[close]] するか、鍵が違うなど、続けられないときだけ終わります。
    *
    * 自分とほかのボットの発言は渡しません。ボット同士が答え合って、止まらなくなるからです。
    */
  def listen(hear: Heard => Unit): Unit

  /** `place` に書きます。だれかを呼び出す書き方は、[[Chat.quiet]] で消してから渡します。 */
  def post(place: String, text: String): Unit
}

object Chat {

  /** 呼び出し（メンション）や、見た目と違うリンクにならない形にします。よそのゴーストの言葉をそのまま書いても、だれにも通知しません。 */
  def quiet(text: String): String =
    text.replace("@", "＠").replace("[", "［").replace("://", "：／／")

  /** 鍵や設定が違うので、つなぎ直しても直らない失敗です。 */
  final class Refused(message: String) extends RuntimeException(message)

  /** `attempt` が `true` を返す間、続けます。失敗したら 1 秒から 60 秒まで、間を倍に広げながらやり直します。 */
  private[outing] def persist(open: () => Boolean)(attempt: => Unit): Unit = {
    Iterator
      .iterate(1000L)(before => math.min(before * 2, 60000L))
      .takeWhile(_ => open())
      .find(wait => {
        val done = Try(attempt)
        done.failed.foreach({
          case refused: Refused => throw refused
          case problem          =>
            if (open()) {
              // 例外の文には、鍵を入れていません
              Console.err.println(s"つなぎ直します（${wait / 1000} 秒後）: $problem")
              Thread.sleep(wait)
            }
        })
        done.isSuccess
      }): Unit
  }
}

/** チャットで話す場所です。
  *
  * @param place 台詞を書く場所です。まだ決まっていなければ `None` です
  * @param own 住んでいるゴーストの名前です。ほかのゴーストの台詞にだけ、名前を付けます
  * @param patience 話しかけてから、だれかの返事を待つ時間です
  */
final class ChatStage(
    chat: Chat,
    place: () => Option[String],
    own: String,
    patience: FiniteDuration
) extends Stage {
  private val waiting =
    AtomicReference(Option.empty[(String, Promise[Heard])])

  override def speak(
      name: String,
      agent: String,
      script: String
  ): Either[String, Unit] =
    post(name, SakuraScript.lines(script)).map(_ => ())

  /** 書いた場所で、次に自分あてに話した人の言葉を、返事にします。 */
  override def talk(name: String, sentence: String): Either[String, Spoken] = {
    val answer = Promise[Heard]()
    place().foreach(at => waiting.set(Some(at -> answer)))
    val spoken =
      post(name, sentence).map(_ => {
        // だれも答えなければ、返事の無い相手と同じです
        Try(Await.result(answer.future, patience))
          .fold(_ => Spoken("", ""), heard => Spoken(heard.speaker, heard.text))
      })
    waiting.set(None)
    spoken
  }

  /** ゴーストが待っている返事なら受け取って、`true` を返します。 */
  def answers(heard: Heard): Boolean =
    waiting.get().exists((at, answer) => {
      at == heard.place && answer.trySuccess(heard)
    })

  private def post(name: String, text: String): Either[String, String] = {
    val shown = if (name == own) text else s"【$name】$text"
    for {
      at <- place().toRight("no-place")
      _ <- Try(chat.post(at, Chat.quiet(shown))).toEither.left.map(problem => {
        s"chat ${problem.getClass.getSimpleName}"
      })
    } yield at
  }
}
