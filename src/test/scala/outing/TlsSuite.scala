package outing

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import scala.concurrent.duration.*
import scala.util.Try
import scala.util.Using

/** 家と行き先を、相互 TLS でつなぎます。 */
class TlsSuite extends munit.FunSuite with Travel {
  override val munitTimeout: Duration = 2.minutes

  /** `name` の鍵と証明書のある、新しいフォルダーです。 */
  private def folder(name: String): Path = {
    val made = Files.createTempDirectory("tls").resolve(name)
    Tls.create(made, name): Unit
    made
  }

  /** `folder` で、`certificate` の相手を信頼します。 */
  private def trust(folder: Path, certificate: Path): Unit =
    Files.copy(
      certificate,
      folder.resolve("trusted").resolve(certificate.getFileName)
    ): Unit

  private def pair(): (Path, Path) = (folder("home"), folder("away"))

  test("相互 TLS で、行って、話して、帰る") {
    val (home, away) = pair()
    trust(home, away.resolve("away.crt"))
    trust(away, home.resolve("home.crt"))
    between(Baseware.lantern, Some(Tls(home) -> Tls(away)))(
      (house, target, screens, _) => {
        assert(target.address.startsWith("https://"), target.address)
        assertEquals(goOut(house, target), "back outings=1 talks=1 recent=1 faded=0")
        assertEquals(goOut(house, target), "back outings=2 talks=2 recent=2 faded=0")
        assert(screens.take().exists(_.startsWith("先: ")))
      }
    )
  }

  test("行き先が知らない証明書の家からは、入れない") {
    val (home, away) = pair()
    trust(home, away.resolve("away.crt"))
    // 名前は同じでも、別の鍵の証明書です
    trust(away, folder("home").resolve("home.crt"))
    refused(home, away)
  }

  test("家が知らない証明書の行き先へは、出かけない") {
    val (home, away) = pair()
    trust(home, folder("away").resolve("away.crt"))
    trust(away, home.resolve("home.crt"))
    refused(home, away)
  }

  private def refused(home: Path, away: Path): Unit =
    between(Baseware.lantern, Some(Tls(home) -> Tls(away)))(
      (house, target, screens, _) => {
        assertEquals(goOut(house, target), "back outings=1 talks=0 recent=0 faded=0")
        val told = screens.take()
        assert(told.forall(_.startsWith("家: ")), told)
        assert(told.last.contains("今日は家にいます"), told)
      }
    )

  test("証明書を見せない相手は、家も行き先も断る") {
    val (home, away) = pair()
    trust(home, away.resolve("away.crt"))
    trust(away, home.resolve("home.crt"))
    between(Baseware.lantern, Some(Tls(home) -> Tls(away)))(
      (house, target, _, _) => {
        Seq(house.port, target.port).foreach(port => {
          intercept[IOException](handshake(port))
        })
      }
    )
  }

  // どの証明書も信用し、こちらの証明書は見せません
  private def handshake(port: Int): Unit = {
    val anyone = new X509TrustManager {
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
      override def checkClientTrusted(
          chain: Array[X509Certificate],
          kind: String
      ): Unit = ()
      override def checkServerTrusted(
          chain: Array[X509Certificate],
          kind: String
      ): Unit = ()
    }
    val context = SSLContext.getInstance("TLS")
    context.init(Array.empty, Array(anyone), SecureRandom())
    Using.resource(context.getSocketFactory.createSocket("127.0.0.1", port))({
      case tls: SSLSocket =>
        // TLS 1.3 では、こちらの証明書が無くて拒否されても、読むまで分かりません
        tls.setEnabledProtocols(Array("TLSv1.2"))
        tls.startHandshake()
      case other => fail(s"not TLS: $other")
    })
  }

  test("HTTPS と HTTP を混ぜた設定では、起動しない") {
    val (home, away) = pair()
    trust(home, away.resolve("away.crt"))
    val own = Place("home", "127.0.0.1", Outing.freePort, secure = true)
    val plain = Place("away", "127.0.0.1", 1)
    val bridge = Bridge(SstpStage(Sstp.local(1), None, None, _ => 0))
    val mixed =
      Seq(
        Try(Outing.home(own, Seq(plain), bridge, Some(Tls(home)))),
        Try(Outing.home(plain, Seq(own), bridge))
      )
    assert(mixed.forall(_.isFailure), mixed)
  }

  test("鍵は、ほかのユーザーが読めず、上書きもしない") {
    val home = folder("home")
    val own = home.resolve("own.p12")
    assertEquals(
      PosixFilePermissions.toString(Files.getPosixFilePermissions(own)),
      "rw-------"
    )
    val before = Files.readAllBytes(own).toSeq
    intercept[FileAlreadyExistsException](Tls.create(home, "home"))
    assertEquals(Files.readAllBytes(own).toSeq, before)
    // 相手の証明書が無いうちは、始められません
    assert(Try(Tls(home)).isFailure)
  }
}
