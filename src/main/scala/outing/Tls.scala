package outing

import io.github.kijuky.jade.common.Security
import jade.core.Profile
import jade.mtp.http.https.HTTPSTrustManager
import jade.mtp.http.https.KeyStoreKeyManager

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.HexFormat
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import scala.jdk.CollectionConverters.*
import scala.sys.process.Process
import scala.sys.process.ProcessLogger
import scala.util.Using

/** 相互 TLS の鍵と、信頼する相手です。
  *
  * `folder` の `own.p12` が自分の鍵、`trusted` の中の `.crt` が、つないでよい相手の証明書です。
  * 相手は証明書そのもので見分けるので、ホスト名は照合しません。
  */
final class Tls(folder: Path) {
  private val own = folder.resolve(Tls.Own)
  if (!Files.exists(own))
    sys.error(s"$own がありません。outing certificate で作ります")

  private val trust: X509TrustManager = Tls.trustManager(folder)

  /** オリジナルの JADE の、起動の設定です。 */
  def jade: Seq[(String, String)] =
    Seq(
      "keyManagerClass" -> classOf[KeyStoreKeyManager].getName,
      "keyStoreType" -> "PKCS12",
      "keyStoreFile" -> own.toString,
      "keyStorePass" -> Tls.Password,
      "trustManagerClass" -> classOf[TrustedOnly].getName,
      "needClientAuth" -> "yes"
    ).map((name, value) => s"jade_mtp_http_https_$name" -> value) :+
      (TrustedOnly.Folder -> folder.toString)

  /** jade-on-zio の設定です。 */
  def zio: Security = {
    val keys =
      KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(Tls.load(own), Tls.Password.toCharArray)
    val context = SSLContext.getInstance("TLS")
    context.init(keys.getKeyManagers, Array(trust), null)
    Security(Some(context), None, requireClientCertificate = true)
  }
}

object Tls {
  private val Own = "own.p12"
  private val Trusted = "trusted"

  // PKCS12 には要りますが、隣に置く値なので、鍵を守るのはファイルの権限です
  private val Password = "ghost-outing"

  /** `folder` に、`name` の鍵と自己署名の証明書を作ります。返るのは、相手に渡す証明書と、その SHA-256 です。 */
  def create(folder: Path, name: String): (Path, String) = {
    Files.createDirectories(folder.resolve(Trusted))
    val own = folder.resolve(Own)
    if (Files.exists(own)) throw FileAlreadyExistsException(own.toString)
    // できあがるまでは、ほかのユーザーが読めないフォルダーに置きます
    val fresh = Files.createTempDirectory(folder, "new").resolve(Own)
    try {
      generate(fresh, name)
      if (Files.getFileStore(fresh).supportsFileAttributeView("posix"))
        Files.setPosixFilePermissions(
          fresh,
          PosixFilePermissions.fromString("rw-------")
        )
      val certificate = load(fresh).getCertificate(Alias).getEncoded
      val shown = folder.resolve(s"$name.crt")
      val body = Base64.getMimeEncoder(64, "\n".getBytes).encodeToString(certificate)
      Files.writeString(
        shown,
        s"-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
      )
      Files.move(fresh, own)
      shown -> HexFormat.ofDelimiter(":").withUpperCase.formatHex(
        MessageDigest.getInstance("SHA-256").digest(certificate)
      )
    } finally {
      Files.deleteIfExists(fresh)
      Files.delete(fresh.getParent)
    }
  }

  private val Alias = "own"

  private def generate(file: Path, name: String): Unit = {
    val output = StringBuilder()
    val status =
      Process(
        Seq(
          Path.of(System.getProperty("java.home"), "bin", "keytool").toString,
          "-genkeypair",
          "-keyalg",
          "EC",
          "-groupname",
          "secp256r1",
          "-alias",
          Alias,
          "-dname",
          s"CN=$name",
          "-validity",
          "3650",
          "-storetype",
          "PKCS12",
          "-storepass",
          Password,
          "-keystore",
          file.toString
        )
      ).!(ProcessLogger(line => output.append(line).append('\n'): Unit))
    if (status != 0) sys.error(s"証明書を作れませんでした: $output")
  }

  private def load(file: Path): KeyStore = {
    val store = KeyStore.getInstance("PKCS12")
    Using.resource(Files.newInputStream(file))(
      store.load(_, Password.toCharArray)
    )
    store
  }

  private[outing] def trustManager(folder: Path): X509TrustManager = {
    val trusted = folder.resolve(Trusted)
    val files =
      if (!Files.isDirectory(trusted)) Seq.empty
      else
        Using.resource(Files.list(trusted))(
          _.iterator.asScala.filter(_.toString.endsWith(".crt")).toSeq
        )
    if (files.isEmpty)
      sys.error(s"$trusted に、相手の証明書（.crt）を置いてください")
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, null)
    val factory = CertificateFactory.getInstance("X.509")
    files.foreach(file => {
      Using.resource(Files.newInputStream(file))(input => {
        store.setCertificateEntry(
          file.getFileName.toString,
          factory.generateCertificate(input)
        )
      })
    })
    val managers =
      TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    managers.init(store)
    managers.getTrustManagers
      .collectFirst({ case found: X509TrustManager => found })
      .getOrElse(sys.error("no X509TrustManager"))
  }
}

/** オリジナルの JADE に渡す、[[Tls]] の信頼する相手です。JADE が、名前からインスタンスを作ります。 */
final class TrustedOnly extends HTTPSTrustManager {
  private var trust = Option.empty[X509TrustManager]

  override def init(profile: Profile): Unit =
    trust = Some(
      Tls.trustManager(Path.of(profile.getParameter(TrustedOnly.Folder, "")))
    )

  private def ready: X509TrustManager =
    trust.getOrElse(sys.error("init has not been called"))

  override def getAcceptedIssuers: Array[X509Certificate] =
    ready.getAcceptedIssuers

  override def checkClientTrusted(
      chain: Array[X509Certificate],
      kind: String
  ): Unit = ready.checkClientTrusted(chain, kind)

  override def checkServerTrusted(
      chain: Array[X509Certificate],
      kind: String
  ): Unit = ready.checkServerTrusted(chain, kind)
}

object TrustedOnly {

  /** [[Tls]] のフォルダーを書く、JADE の起動の設定です。 */
  val Folder = "outing_tls"
}
