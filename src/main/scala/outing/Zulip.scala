package outing

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap
import scala.util.matching.Regex

/** Zulip への接続です。イベントのキューを登録し、ロングポーリングで取りに行きます。
  *
  * 反応するのは、1 対 1 のダイレクトメッセージと、チャンネルでのメンションです。全員あてのメンションには反応しません。
  *
  * 書く場所は、`channel/<チャンネル名か ID>/<トピック>` か `direct/<ユーザー ID>` です。
  *
  * @param site `https://chat.example.com` のような、Zulip の URL です
  * @param key ボットの API キーです
  */
final class Zulip(site: String, email: String, key: String) extends Chat {
  private val web = {
    val pair = Base64.getEncoder.encodeToString(
      s"$email:$key".getBytes(StandardCharsets.UTF_8)
    )
    Web(
      s"${site.stripSuffix("/")}/api/v1",
      Map("Authorization" -> s"Basic $pair", "User-Agent" -> "ghost-outing")
    )
  }
  private val open = AtomicBoolean(true)
  private val bots = TrieMap.empty[Long, Boolean]

  override def close(): Unit = open.set(false)

  override def listen(hear: Heard => Unit): Unit = {
    // 一時的な失敗では、同じキューの続きから受け取り直します。その間の発言も届きます
    var queue = Option.empty[Zulip.Queue]
    while (open.get()) {
      Chat.persist(() => open.get())({
        val current = queue.getOrElse(register())
        queue = Some(current)
        queue = poll(current, hear)
      })
    }
  }

  private def register(): Zulip.Queue = {
    val me = checked(web.get("/users/me"), "users/me").body
    val own = Zulip.Me(me("user_id").num.toLong, me("full_name").str)
    val queue =
      checked(
        web.form(
          "/register",
          "event_types" -> """["message"]""",
          "apply_markdown" -> "false"
        ),
        "register"
      ).body
    println(s"Zulip につながりました（${own.name}）")
    Zulip.Queue(
      queue("queue_id").str,
      queue("last_event_id").num.toLong,
      own
    )
  }

  /** イベントを 1 回取りに行き、続きを返します。キューが期限切れなら `None` で、登録からやり直します。期限切れの間の発言は届きません。 */
  private def poll(
      queue: Zulip.Queue,
      hear: Heard => Unit
  ): Option[Zulip.Queue] = {
    // イベントが無くても、1 分ほどで heartbeat が返ります。仕様は、それより長い 90 秒を待つ目安にしています
    val query =
      Web.query("queue_id" -> queue.id, "last_event_id" -> queue.last.toString)
    val reply = web.get(s"/events?$query", 90)
    Option.unless(reply.text("code").contains("BAD_EVENT_QUEUE_ID"))({
      val events = checked(reply, "events").body("events").arr.toSeq
      events.flatMap(heard(queue.own, _)).foreach(hear)
      queue.copy(last =
        (queue.last +: events.map(_("id").num.toLong)).max
      )
    })
  }

  override def post(place: String, text: String): Unit = {
    val target =
      place.split("/", 3) match {
        case Array("channel", channel, topic) =>
          Seq("type" -> "stream", "to" -> channel, "topic" -> topic)
        case Array("direct", user) =>
          Seq("type" -> "direct", "to" -> s"[$user]")
        case _ => sys.error(s"not a place: $place")
      }
    checked(
      web.form("/messages", (target :+ "content" -> text)*),
      "messages"
    ): Unit
  }

  private def heard(own: Zulip.Me, event: ujson.Value): Option[Heard] =
    Option
      .when(event("type").str == "message")(event("message"))
      .filter(message => {
        val sender = message("sender_id").num.toLong
        sender != own.id && isForMe(message, event("flags")) && !isBot(sender)
      })
      .map(message => {
        val place =
          if (message("type").str == "private")
            s"direct/${message("sender_id").num.toLong}"
          else
            s"channel/${message("stream_id").num.toLong}/${message("subject").str}"
        Heard(
          place,
          message("sender_full_name").str,
          own.mention.replaceAllIn(message("content").str, "").trim
        )
      })

  private def isForMe(message: ujson.Value, flags: ujson.Value): Boolean =
    if (message("type").str == "private")
      // 自分と相手だけのものです。グループのダイレクトメッセージでは、呼ばれたときも含めて黙ります
      message("display_recipient").arr.size <= 2
    else flags.arr.exists(_.str == "mentioned")

  /** ボットかどうかは、メッセージには書かれていないので、尋ねて覚えておきます。分からない相手は、ボットとして扱います。 */
  private def isBot(user: Long): Boolean =
    bots.getOrElseUpdate(
      user, {
        val reply = web.get(s"/users/$user")
        !reply.isSuccess ||
        reply.body("user").obj.get("is_bot").forall(_.bool)
      }
    )

  private def checked(reply: Web.Reply, what: String): Web.Reply =
    if (reply.status == 401 || reply.text("code").contains("INVALID_API_KEY"))
      throw Chat.Refused("Zulip に断られました。ボットのメールアドレスと API キーを確かめてください")
    else reply.orFail(what)
}

private object Zulip {

  /** 登録したキューと、受け取り終えた最後のイベントの番号です。 */
  final case class Queue(id: String, last: Long, own: Me)

  final case class Me(id: Long, name: String) {

    /** `@**名前**` か `@**名前|ID**` です。 */
    val mention: Regex =
      s"""@\\*\\*${Regex.quote(name)}(\\|$id)?\\*\\*""".r
  }
}
