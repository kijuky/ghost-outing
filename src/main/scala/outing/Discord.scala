package outing

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import scala.annotation.tailrec
import scala.util.Random
import scala.util.Try

/** Discord への接続です。Gateway の WebSocket で受け取り、HTTP の API で書きます。
  *
  * デフォルトでは、ダイレクトメッセージと、自分へのメンションだけに反応します。どちらも、Message Content Intent が無くても読めます。
  *
  * 書く場所は、チャンネルの ID です。
  *
  * @param all チャンネルの普通の発言にも反応するかどうかです。開発者ページで Message Content Intent をオンにしておきます
  * @param api テストで、模擬の API に差し替えます
  */
final class Discord(
    token: String,
    all: Boolean,
    api: String = "https://discord.com/api/v10"
) extends Chat {
  import Discord.*

  private val web =
    Web(
      api,
      Map(
        "Authorization" -> s"Bot $token",
        // 仕様が求める形です
        "User-Agent" -> "DiscordBot (https://example.com/ghost-outing, 0.1)"
      )
    )
  private val client = HttpClient.newHttpClient()
  private val open = AtomicBoolean(true)

  override def close(): Unit = open.set(false)

  override def listen(hear: Heard => Unit): Unit =
    listen(None, hear)

  @tailrec
  private def listen(session: Option[Session], hear: Heard => Unit): Unit =
    if (open.get()) {
      var next = session
      // つながらないときは、間を広げながらやり直します
      Chat.persist(() => open.get())({
        next = connect(next, hear)
      })
      // IDENTIFY は 5 秒に 1 回、24 時間に 1000 回までです。続きから始められないときは、少し待ちます
      if (next.isEmpty && open.get()) Thread.sleep(5000 + Random.nextInt(1000))
      listen(next, hear)
    }

  override def post(place: String, text: String): Unit = {
    require(place.matches("[0-9]+"), "not a channel ID")
    checked(
      web.json(
        s"/channels/$place/messages",
        ujson.Obj(
          "content" -> text.take(2000),
          // 本文に何が書かれていても、だれも呼び出しません
          "allowed_mentions" -> ujson.Obj("parse" -> ujson.Arr())
        )
      ),
      "messages"
    ): Unit
  }

  /** 1 回つないで、切れるまで受け取ります。返るのは、続きから始められるときの、その情報です。 */
  private def connect(
      session: Option[Session],
      hear: Heard => Unit
  ): Option[Session] = {
    val url =
      session.fold(
        checked(web.get("/gateway/bot"), "gateway/bot").body("url").str
      )(_.url)
    val frames = LinkedBlockingQueue[Frame]()
    val socket =
      client
        .newWebSocketBuilder()
        .buildAsync(
          URI.create(s"${url.stripSuffix("/")}/?v=10&encoding=json"),
          Listening(frames)
        )
        .get(20, TimeUnit.SECONDS)
    try Conversation(socket, frames, session, hear).run()
    // 1000 と 1001 で閉じると、続きから始められなくなります
    finally Try(socket.sendClose(4000, "").get(3, TimeUnit.SECONDS)): Unit
  }

  /** 1 本の WebSocket での会話です。受け取りとハートビートを、1 つのスレッドで順に行います。 */
  private final class Conversation(
      socket: WebSocket,
      frames: LinkedBlockingQueue[Frame],
      private var session: Option[Session],
      hear: Heard => Unit
  ) {
    private var sequence = session.flatMap(_.sequence)
    private var me = session.map(_.me)
    private var interval = 0L
    private var beatAt = 0L
    private var acknowledged = true

    def run(): Option[Session] = {
      hello()
      session match {
        case Some(before) =>
          send(
            6,
            ujson.Obj(
              "token" -> token,
              "session_id" -> before.id,
              "seq" -> number(sequence)
            )
          )
        case None =>
          send(
            2,
            ujson.Obj(
              "token" -> token,
              "intents" -> intents,
              "properties" -> ujson.Obj(
                "os" -> "linux",
                "browser" -> "ghost-outing",
                "device" -> "ghost-outing"
              )
            )
          )
      }
      receive()
    }

    private def hello(): Unit =
      frames.poll(20, TimeUnit.SECONDS) match {
        case Frame.Text(frame) if frame("op").num.toInt == 10 =>
          interval = frame("d")("heartbeat_interval").num.toLong
          // 最初の 1 回は、いっせいに送らないように、ずらします
          beatAt = now + (interval * Random.nextDouble()).toLong
        case _ => sys.error("no hello from the gateway")
      }

    @tailrec
    private def receive(): Option[Session] =
      if (!open.get()) resumable
      else
        Option(
          frames.poll(
            math.max(0, math.min(beatAt - now, 1000)),
            TimeUnit.MILLISECONDS
          )
        ) match {
          case None if now < beatAt => receive()
          // 前のハートビートに答えが無ければ、切れています
          case None if !acknowledged => resumable
          case None                  =>
            beat()
            beatAt = now + interval
            acknowledged = false
            receive()
          case Some(Frame.Closed(code)) => closed(code)
          case Some(Frame.Text(frame))  =>
            frame("s").numOpt.foreach(at => sequence = Some(at.toLong))
            frame("op").num.toInt match {
              case 0 =>
                dispatch(frame("t").str, frame("d"))
                receive()
              case 1 =>
                beat()
                receive()
              case 7                         => resumable
              case 9 if frame("d").bool      => resumable
              case 9                         => None
              case 11                        =>
                acknowledged = true
                receive()
              case _ => receive()
            }
        }

    private def closed(code: Int): Option[Session] =
      if (Fatal.contains(code))
        throw Chat.Refused(s"Discord に断られました ($code)。${Fatal(code)}")
      else if (Set(1000, 1001, 4007, 4009).contains(code)) None
      else resumable

    private def resumable: Option[Session] =
      session.map(_.copy(sequence = sequence))

    private def dispatch(name: String, data: ujson.Value): Unit =
      name match {
        case "READY" =>
          val own = data("user")("id").str
          me = Some(own)
          session = Some(
            Session(
              data("session_id").str,
              data("resume_gateway_url").str,
              own,
              sequence
            )
          )
          println("Discord につながりました")
        case "MESSAGE_CREATE" =>
          me.flatMap(heard(_, data)).foreach(hear)
        case _ => ()
      }

    private def beat(): Unit = send(1, number(sequence))

    private def send(op: Int, data: ujson.Value): Unit =
      socket
        .sendText(ujson.write(ujson.Obj("op" -> op, "d" -> data)), true)
        .get(20, TimeUnit.SECONDS): Unit
  }

  // GUILD_MESSAGES と DIRECT_MESSAGES です。普通の発言も読むときだけ、MESSAGE_CONTENT を足します
  private def intents: Int =
    (1 << 9) | (1 << 12) | (if (all) 1 << 15 else 0)

  private def heard(me: String, message: ujson.Value): Option[Heard] = {
    val fields = message.obj
    val author = message("author").obj
    val isPerson =
      author("id").str != me && !author.get("bot").exists(_.bool) &&
        !fields.contains("webhook_id")
    val isDirect = !fields.contains("guild_id")
    val isMentioned = message("mentions").arr.exists(_("id").str == me)
    val text =
      message("content").str.replaceAll(s"<@!?$me>", "").trim
    Option.when(
      isPerson && (isDirect || isMentioned || all) && text.nonEmpty
    )(
      Heard(
        message("channel_id").str,
        author
          .get("global_name")
          .flatMap(_.strOpt)
          .getOrElse(author("username").str),
        text
      )
    )
  }

  private def checked(reply: Web.Reply, what: String): Web.Reply =
    if (reply.status == 401)
      throw Chat.Refused("Discord に断られました。ボットのトークンを確かめてください")
    else reply.orFail(what)
}

private object Discord {
  final case class Session(
      id: String,
      url: String,
      me: String,
      sequence: Option[Long]
  )

  enum Frame {
    case Text(value: ujson.Value)
    case Closed(code: Int)
  }

  /** つなぎ直してはいけない閉じ方です。 */
  private val Fatal =
    Map(
      4004 -> "トークンを確かめてください",
      4010 -> "接続の設定が違います",
      4011 -> "接続の設定が違います",
      4012 -> "API のバージョンが違います",
      4013 -> "Intent の指定が違います",
      4014 -> "開発者ページで、Message Content Intent をオンにしてください"
    )

  private def number(value: Option[Long]): ujson.Value =
    value.fold(ujson.Null)(at => ujson.Num(at.toDouble))

  private def now: Long = System.nanoTime / 1000000

  /** 届いたものを、順番のまま `frames` に入れます。 */
  private final class Listening(frames: LinkedBlockingQueue[Frame])
      extends WebSocket.Listener {
    private val partial = StringBuilder()

    override def onText(
        socket: WebSocket,
        data: CharSequence,
        last: Boolean
    ): CompletionStage[?] = {
      partial.append(data)
      if (last) {
        frames.put(
          Try(ujson.read(partial.toString))
            .fold(_ => Frame.Closed(1006), Frame.Text(_))
        )
        partial.clear()
      }
      socket.request(1)
      null
    }

    override def onClose(
        socket: WebSocket,
        code: Int,
        reason: String
    ): CompletionStage[?] = {
      frames.put(Frame.Closed(code))
      null
    }

    override def onError(socket: WebSocket, problem: Throwable): Unit =
      frames.put(Frame.Closed(1006))
  }
}
