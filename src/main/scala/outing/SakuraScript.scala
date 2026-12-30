package outing

import scala.annotation.tailrec

/** よそから来たさくらスクリプトを、許可したタグだけで組み立て直します。
  *
  * 危ないタグを探して消すのではなく、読めた部品のうち許可したものだけから、新しい文字列を作ります。知らないタグは、引数ごと落とします。
  * 部品の外の `\` と `%` は全角にするので、残った文字がつながって、別のタグや環境変数になることもありません。
  */
object SakuraScript {

  /** 1 つの台詞の、文字数の上限です。 */
  val MostCharacters = 400

  /** 1 つの台詞の、待ち時間の合計の上限（ミリ秒）です。 */
  val MostWait = 5000

  private enum Part {
    case Letters(text: String)

    /** 許可したタグです。`written` は、決まった形に書き直したものです。 */
    case Tag(written: String, delay: Int)
    case Dropped
  }

  /** 表示してよい形にします。残る言葉が無ければ `None` です。 */
  def speakable(source: String): Option[String] = {
    val parts = limited(parse(source))
    Option.when(parts.exists(isWord))(
      parts.collect {
        case Part.Letters(text)   => text
        case Part.Tag(written, _) => written
      }.mkString + "\\e"
    )
  }

  /** タグをすべて落とした、言葉だけです。改行のタグは、空白にします。 */
  def words(source: String): String = plain(source, " ")

  /** [[words]] と同じですが、改行のタグを改行にします。複数行を書ける場所で使います。 */
  def lines(source: String): String = plain(source, "\n")

  private def plain(source: String, newline: String): String =
    limited(parse(source))
      .collect {
        case Part.Letters(text)                               => text
        case Part.Tag(written, _) if written.startsWith("\\n") => newline
      }
      .mkString
      .trim

  /** 名前に使える形にします。 */
  def name(source: String): String =
    words(source).filterNot("[]【】,".contains(_)).take(20).trim

  /** 台詞に含まれる待ち時間（ミリ秒）です。 */
  def waiting(source: String): Int =
    parse(source).collect { case Part.Tag(_, wait) => wait }.sum

  private def isWord(part: Part): Boolean =
    part match {
      case Part.Letters(text) => !text.isBlank
      case _                  => false
    }

  /** 文字数と待ち時間を、上限までにします。 */
  private def limited(parts: Seq[Part]): Seq[Part] = {
    val (_, _, kept) =
      parts.foldLeft((MostCharacters, MostWait, Vector.empty[Part])) {
        case ((letters, wait, done), Part.Letters(text)) =>
          val end = text.offsetByCodePoints(
            0,
            math.min(letters, text.codePointCount(0, text.length))
          )
          val shown = text.take(end)
          val left = letters - shown.codePointCount(0, shown.length)
          (left, wait, done :+ Part.Letters(shown))
        case ((letters, wait, done), tag: Part.Tag) if tag.delay <= wait =>
          (letters, wait - tag.delay, done :+ tag)
        case (before, _) => before
      }
    kept
  }

  private def parse(source: String): Seq[Part] =
    parse(source, Vector.empty)

  @tailrec
  private def parse(rest: String, done: Vector[Part]): Vector[Part] =
    if (rest.isEmpty) done
    else if (rest.head == '\\') {
      val (part, next) = tag(rest.tail)
      part match {
        // \e の後ろは、ベースウェアも読みません
        case Part.Tag("\\e", _) => done
        case _                  => parse(next, done :+ part)
      }
    } else {
      val (letters, next) = rest.span(_ != '\\')
      val shown = letters.flatMap(letter).mkString
      // 前のタグの引数に見えないように、始まりの角かっこは全角にします
      val apart = if (shown.startsWith("[")) "［" + shown.tail else shown
      parse(next, done :+ Part.Letters(apart))
    }

  /** 1 行のヘッダーに収まり、向きを変えたり隠れたりしない文字だけを残します。 */
  private def letter(char: Char): Option[Char] =
    if (char == '%') Some('％')
    else if (char == '\t') Some(' ')
    else
      Option.unless(
        char.isControl || Character.getType(char) == Character.FORMAT ||
          char == '\u2028' || char == '\u2029'
      )(char)

  private val Head = """(_*)([^_\[])""".r

  /** `\` の後ろを読み、部品と残りを返します。 */
  private def tag(rest: String): (Part, String) =
    Head.findPrefixMatchOf(rest) match {
      case Some(head) =>
        val name = head.matched
        val (argument, next) = bracket(rest.drop(name.length))
        // \s5、\w9 のような、角かっこの無い古い書き方です
        val digit = next.headOption.filter(_ => argument.isEmpty)
        name match {
          case "\\" => (Part.Letters("＼"), rest.drop(1))
          case "%"  => (Part.Letters("％"), rest.drop(1))
          case "0" | "h" | "1" | "u" if argument.isEmpty =>
            (Part.Tag(s"\\$name", 0), next)
          case "e"                     => (Part.Tag("\\e", 0), next)
          case "n" if argument.isEmpty => (Part.Tag("\\n", 0), next)
          case "n" if argument.contains("half") =>
            (Part.Tag("\\n[half]", 0), next)
          case "s" | "w" | "b" | "i" | "p" if digit.exists(isDigit) =>
            (old(name, next.head), next.tail)
          case _ => (argument.fold(Part.Dropped)(modern(name, _)), next)
        }
      // 名前の無い \ や \[ です
      case None => (Part.Dropped, bracket(rest.dropWhile(_ == '_'))._2)
    }

  private def old(name: String, digit: Char): Part =
    name match {
      case "s" => Part.Tag(s"\\s[$digit]", 0)
      case "w" => Part.Tag(s"\\w$digit", (digit - '0') * 50)
      case _   => Part.Dropped
    }

  private def modern(name: String, argument: String): Part =
    name match {
      case "s" if argument.matches("[0-9]{1,5}") =>
        Part.Tag(s"\\s[$argument]", 0)
      case "_w" if argument.matches("[0-9]{1,5}") =>
        Part.Tag(s"\\_w[$argument]", argument.toInt)
      case _ => Part.Dropped
    }

  private def isDigit(char: Char): Boolean =
    '0' <= char && char <= '9'

  /** `[...]` の中身と、その後ろです。引用符の中と `\]` は、終わりとして数えません。閉じていなければ、最後まで引数です。 */
  private def bracket(rest: String): (Option[String], String) =
    if (!rest.startsWith("[")) (None, rest)
    else {
      val end = closing(rest, 1, false)
      (Some(rest.slice(1, end)), rest.drop(end + 1))
    }

  @tailrec
  private def closing(text: String, at: Int, quoted: Boolean): Int =
    if (at >= text.length) text.length
    else
      text(at) match {
        case '\\'           => closing(text, at + 2, quoted)
        case '"'            => closing(text, at + 1, !quoted)
        case ']' if !quoted => at
        case _              => closing(text, at + 1, quoted)
      }
}
