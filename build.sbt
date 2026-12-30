// kijuky/jade の、公開前の WASM のモジュールを使います。最初だけ、sbt が取得してビルドします。
// 公開された後は、"io.github.kijuky" %% "jade-wasm" % "<version>" のような依存に置き換えられます
val jade =
  uri(
    "https://github.com/kijuky/jade.git#1e9e73c421162f540311d8a524ec5de095a2f741"
  )

val stage = taskKey[Unit]("target/stage に、実行に要る jar を集めます")

lazy val outing =
  project
    .in(file("."))
    .dependsOn(
      ProjectRef(jade, "jade-wasm"),
      ProjectRef(jade, "jade-on-zio-wasm")
    )
    .settings(
      name := "ghost-outing",
      scalaVersion := "3.10.1",
      scalacOptions ++=
        Seq("-no-indent", "-old-syntax", "-deprecation", "-feature", "-Werror", "-Wunused:all"),
      libraryDependencies ++=
        Seq(
          "com.lihaoyi" %% "ujson" % "4.4.3",
          "org.scalameta" %% "munit" % "1.3.7" % Test
        ),
      // JADE の Runtime は JVM に 1 つなので、テストは別の JVM で、スイートを 1 つずつ動かします
      Test / fork := true,
      Test / testForkedParallel := false,
      Test / javaOptions ++=
        Seq("-Dstdout.encoding=UTF-8", "--sun-misc-unsafe-memory-access=allow"),
      Compile / mainClass := Some("outing.Main"),
      stage := {
        val converter = fileConverter.value
        val folder = baseDirectory.value / "target" / "stage"
        IO.delete(folder)
        (Runtime / fullClasspathAsJars).value.zipWithIndex.foreach((jar, at) => {
          val file = converter.toPath(jar.data).toFile
          IO.copyFile(file, folder / s"$at-${file.getName}")
        })
      }
    )
