package outing

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import scala.collection.concurrent.TrieMap
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

/** 家の側で覚えておくことです。
  *
  * @param away 出かけているかどうかです
  * @param target 行き先の名前です
  * @param place 台詞を書く、チャットの場所です
  * @param state ゴーストが、最後に預けた記憶です
  */
final case class Entry(
    away: Boolean = false,
    target: Option[String] = None,
    place: Option[String] = None,
    state: Option[String] = None
)

/** [[Entry]] を、`file` に書いておきます。家を起動し直しても、ゴーストが 2 人にならず、記憶も残ります。`None` なら、メモリに置くだけです。 */
final class Diary(file: Option[Path]) {
  private var entry = file.filter(Files.exists(_)).fold(Entry())(read)

  def current: Entry = synchronized(entry)

  def update(change: Entry => Entry): Unit =
    synchronized({
      entry = change(entry)
      file.foreach(write(_, entry))
    })

  /** 橋渡しエージェントが、ゴーストの記憶を預かったときに呼びます。 */
  def keep(handed: Handed): Unit =
    update(
      _.copy(away = handed.step == "leaving", state = Some(handed.state))
    )

  private def read(from: Path): Entry = {
    val stored = Properties()
    Using.resource(Files.newBufferedReader(from))(stored.load)
    val text = (name: String) => Option(stored.getProperty(name))
    Entry(
      text("away").contains("true"),
      text("target"),
      text("place"),
      text("state")
    )
  }

  private def write(to: Path, entry: Entry): Unit = {
    val stored = Properties()
    stored.setProperty("away", entry.away.toString)
    Seq(
      "target" -> entry.target,
      "place" -> entry.place,
      "state" -> entry.state
    ).foreach((name, value) => value.foreach(stored.setProperty(name, _)))
    // 書いている途中で止まっても、前の内容が残るようにします
    val fresh = to.resolveSibling(s"${to.getFileName}.new")
    Using.resource(Files.newBufferedWriter(fresh))(stored.store(_, null))
    Files.move(
      fresh,
      to,
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE
    ): Unit
  }
}

/** ゴーストがチャットに住む家です。人の発言を家のゴーストに渡し、留守の間は代わりに答えます。
  *
  * @param targets 行き先です。言われなければ、最初の行き先へ出かけます
  */
final class Dwelling(
    home: Outing.Home,
    chat: Chat,
    diary: Diary,
    targets: Seq[Place]
) {
  import Dwelling.*

  private val recent = TrieMap.empty[String, Vector[Deadline]]

  /** 家に居ればゴーストが住み始め、出かけたままなら、帰るよう声をかけます。 */
  def start(): Unit = {
    val entry = diary.current
    if (entry.away) target(entry).foreach(home.comeBack)
    else home.live(entry.state)
  }

  /** 1 つの発言に答えます。 */
  def hear(heard: Heard): Unit =
    if (isCalm(heard.place)) {
      val words = SakuraScript.words(heard.text)
      answer(heard, words).foreach(text => {
        Try(chat.post(heard.place, Chat.quiet(text))).failed.foreach(problem => {
          Console.err.println(s"返事を書けませんでした: $problem")
        })
      })
    }

  /** 人に言われなくても出かけます。留守なら、何もしません。 */
  def goOutAlone(): Unit =
    targets.headOption.foreach(goOut(_, None))

  private def answer(heard: Heard, words: String): Option[String] = {
    val entry = diary.current
    val asks = (phrases: Seq[String]) => phrases.exists(words.contains)
    if (entry.away) {
      val where = entry.target.getOrElse("どこか")
      if (asks(Fetch)) Some(fetch(entry))
      else if (asks(Call)) Some(call(entry))
      else Some(s"${Ghost}は、${where}へお出かけ中です。")
    } else if (asks(GoOut)) {
      targets
        .find(target => words.contains(target.name))
        .orElse(targets.headOption)
        .fold(Some("行き先が、まだ決まっていません。"))(target => {
          goOut(target, Some(heard.place))
        })
    } else Some(chatting(heard, words))
  }

  private def chatting(heard: Heard, words: String): String = {
    val speaker = SakuraScript.name(heard.speaker)
    Try(Await.result(home.chat(speaker, words), Patience))
      .map(SakuraScript.lines)
      .getOrElse(s"${Ghost}の返事がありません。")
  }

  /** 出かけるときと帰ったときの台詞は、ゴーストが自分で話します。 */
  private def goOut(target: Place, place: Option[String]): Option[String] =
    if (diary.current.away) None
    else {
      diary.update(entry => {
        entry.copy(
          target = Some(target.name),
          place = place.orElse(entry.place)
        )
      })
      val started = home.goOut(target)
      // 断られたときだけ、すぐに答えが届きます
      Try(Await.result(started, 1.second)).toOption
        .filter(_ == "busy")
        .map(_ => "今、出かける支度をしているところです。")
    }

  private def call(entry: Entry): String =
    if (isComing(entry)) s"声をかけました。${Ghost}は、もうすぐ帰るそうです。"
    else
      s"${Ghost}の返事がありません。出かける前の記憶で戻ってきてもらうなら、「迎えに行く」と言ってください。"

  /** 行き先が止まって、ゴーストが失われたときの手段です。返事があるうちは、2 人にならないように、戻しません。 */
  private def fetch(entry: Entry): String =
    if (isComing(entry)) s"${Ghost}は無事でした。もうすぐ帰るそうです。"
    else {
      home.live(entry.state)
      diary.update(_.copy(away = false))
      s"${Ghost}に、出かける前の記憶で戻ってきてもらいました。"
    }

  private def isComing(entry: Entry): Boolean =
    target(entry).exists(place => {
      Try(Await.result(home.comeBack(place), Patience)).toOption
        .contains("coming")
    })

  private def target(entry: Entry): Option[Place] =
    targets.find(place => entry.target.contains(place.name))

  /** 1 つの場所で答えるのは、1 分に 10 回までです。見分けられなかったボットと答え合っても、止まるようにします。 */
  private def isCalm(place: String): Boolean = {
    val now =
      recent
        .updateWith(place)(before => {
          Some(before.getOrElse(Vector.empty).filter(_.hasTimeLeft()) :+ 1.minute.fromNow)
        })
        .getOrElse(Vector.empty)
    now.size <= MostAnswers
  }
}

object Dwelling {
  val Ghost = "ソラマメ"
  private val MostAnswers = 10
  private val Patience = 10.seconds
  private val GoOut =
    Seq("お出かけして", "おでかけして", "出かけて", "行っておいで", "行ってらっしゃい", "いってらっしゃい")
  private val Call = Seq("帰っておいで", "帰ってきて")
  private val Fetch = Seq("迎えに行")
}
