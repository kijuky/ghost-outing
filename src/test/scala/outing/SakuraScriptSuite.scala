package outing

import scala.util.Random

class SakuraScriptSuite extends munit.FunSuite {
  private def shown(source: String): String =
    SakuraScript.speakable(source).getOrElse("")

  test("許可したタグは残し、古い書き方は決まった形にそろえる") {
    assertEquals(
      shown("""\0\s[5]やあ\w5\n\_w[300]\n[half]\1\s7どうも\e後ろ"""),
      """\0\s[5]やあ\w5\n\_w[300]\n[half]\1\s[7]どうも\e"""
    )
  }

  test("実行、URL、ファイル、終了、切り替えのタグは、引数ごと落とす") {
    Seq(
      """\![open,browser,http://example.com/]""",
      """\![raise,OnUpdate,"a]b",c]""",
      """\![execute,http-get,http://example.com/]""",
      """\j[http://example.com/]""",
      """\-""",
      """\+""",
      """\_+""",
      """\_v[C:\secret.wav]""",
      """\8[a.wav]""",
      """\_b[C:\a.png,0,0]""",
      """\q[押して,OnClose]""",
      """\_a[http://example.com/]リンク\_a""".stripSuffix("""リンク\_a"""),
      """\__q[OnClose]""",
      """\m[1024,0,0]""",
      """\&[ID]""",
      """\_u[0x5C]""",
      """\t""",
      """\c""",
      """\s[-1]""",
      """\b2""",
      """\i[3]"""
    ).foreach(tag => {
      assertEquals(shown(s"前${tag}後"), """前後\e""", tag)
    })
  }

  test("改行でヘッダーを差し込めない") {
    val source = "やあ\r\nID: owned\r\n\r\nEXECUTE SSTP/1.1\u0085\u2028\u0000"
    assertEquals(shown(source), """やあID: ownedEXECUTE SSTP/1.1\e""")
  }

  test("落としたタグの両側がつながっても、新しいタグにならない") {
    assertEquals(
      shown("""\\![open,a] \\\-![b] \"""),
      """＼![open,a] ＼![b] \e"""
    )
    assertEquals(shown("""%username さん \%x"""), """％username さん ％x\e""")
  }

  test("タグのすぐ後ろの角かっこを、引数に見せない") {
    assertEquals(shown("""\n\c[half]や\1\-[あ]"""), """\n や\1\e""".replace(" ", ""))
    assertEquals(shown("\\1\u0000[あ]"), """\1［あ]\e""")
  }

  test("向きを変える文字や隠れる文字を落とす") {
    assertEquals(shown("a\u202Eb\u200Bc\uFEFF"), """abc\e""")
  }

  test("長さと待ち時間に上限がある") {
    assertEquals(shown("あ" * 5000).length, SakuraScript.MostCharacters + 2)
    val waits = shown("あ" + """\_w[4000]""" * 5)
    assertEquals(waits, """あ\_w[4000]\e""")
    // 数えられない大きさは、待たずに落とします
    assertEquals(shown("""あ\_w[999999999999]"""), """あ\e""")
  }

  test("言葉が無ければ、話さない") {
    assertEquals(SakuraScript.speakable("""\0\s[0]\![raise,OnClose] \e"""), None)
  }

  test("乱数で作ったスクリプトから出てくるのは、許可した形だけ") {
    val allowed =
      """([^\\%\p{Cntrl}]|\\[01hu]|\\n(\[half\])?|\\s\[\d{1,5}\]|\\w\d|\\_w\[\d{1,5}\])*\\e"""
    val pieces =
      Vector(
        "\\", "\\\\", "_", "__", "[", "]", "\"", "!", "0", "1", "5", "s", "w",
        "n", "e", "j", "q", "-", "+", "%", "half", "raise,OnClose", ",", "\r\n",
        "\n", "\u0000", "あ", "😀", "\ud83d", "&", "?", " "
      )
    val random = Random(20261230)
    (1 to 50000).foreach(_ => {
      val source =
        Seq.fill(random.nextInt(14))(pieces(random.nextInt(pieces.size))).mkString
      SakuraScript
        .speakable(source)
        .foreach(script => {
          assert(script.matches(allowed), s"$source => $script")
          // もう一度調べても変わりません。出す側と受ける側の 2 回で、結果がぶれません
          assertEquals(SakuraScript.speakable(script), Some(script))
        })
      assert(!SakuraScript.words(source).exists("\\%\r\n".contains(_)))
    })
  }
}
