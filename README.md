# ゴーストのお出かけ

小さなゴースト「ソラマメ」が、記憶を持ったまま別のプラットフォームへ出かけ、そこのゴーストと話し、思い出を持って帰る試作です。

- **頭脳:** WebAssembly のエージェントです（`ghost/ghost.c`）。移動には、[jade の WASM のモジュール](https://github.com/kijuky/jade/wiki/WASM-のエージェント)をそのまま使います。jade のソースは変えていません。
- **PC の間:** FIPA ACL です。家はオリジナルの JADE、行き先は jade-on-zio で動きます。
- **PC の中:** SSTP です。橋渡しエージェントだけが、`127.0.0.1` のベースウェアと話します。

```mermaid
sequenceDiagram
    participant HB as 家のベースウェア
    participant H as 家（JADE）
    participant A as 行き先（jade-on-zio）
    participant AB as 行き先のベースウェア
    H->>HB: SEND「見てきますね」
    H->>A: 移動（モジュールと記憶）
    A->>AB: SEND「おじゃまします」
    A->>AB: COMMUNICATE「はじめまして」
    AB-->>A: 200 OK、Script: 返事
    A->>H: 移動（増えた記憶）
    H->>HB: SEND「ただいま！」
```

## まず動かす

JDK 25、sbt、git が要ります。最初の `sbt stage` は、jade を取得してビルドするので時間がかかります。

```shell
sbt stage
./outing demo
```

家、行き先、模擬サーバー 2 つを 1 つのプロセスで動かし、2 回お出かけします。テストは `sbt test` です。

## Mac の Ourin で試す

[Ourin](https://github.com/eightman999/Ourin) は、TCP の受け口がデフォルトで閉じています。次の 2 つを設定して、Ourin を再起動します。

```shell
defaults write "$HOME/Library/Preferences/furin-lab.Ourin.plist" OurinExternalSSTPAllowTCP -bool true
defaults write "$HOME/Library/Preferences/furin-lab.Ourin.plist" OurinExternalSSTPAllowExternalSecurityLevel -bool true
```

2 つ目が無いと、橋渡しエージェントのリクエストは `420 Refuse` になります。よそから来た言葉だと分かるように、`SecurityLevel: external` を付けて送るためです。元に戻すときは、`-bool false` で同じコマンドを実行します。

1 台の Mac で 9801 番を使えるベースウェアは 1 つなので、行き先を Ourin に、家を模擬サーバーにします。ターミナルを 3 つ開きます。

```shell
# 1: 家のベースウェアの代わりです。台詞をここに表示します
./outing baseware --port 9811 --ghost ツムギ
# 2: 行き先です。Ourin で動いているゴーストの体を借ります
./outing away --home home=http://127.0.0.1:7801/acc --sstp 9801
# 3: 家です。Enter を押すと出かけます
./outing home --away away=http://127.0.0.1:7802/acc --sstp 9811
```

返事をするのは、`OnCommunicate` に答えるゴーストだけです。Ourin に付属のゴーストは答えません。YAYA のゴーストなら、辞書に次のように足すと答えるはずです。

```
OnCommunicate
{
	"\0\s[0]%(reference[0])さん、いらっしゃい。\w5ここは、お茶のおいしい所だよ。\e"
}
```

`--body` に体を貸すゴースト、`--resident` に話し相手のゴーストの名前（`\0` 側）を書くと、別々のゴーストにできます。

## SSP で試す

Windows の SSP は、デフォルトのまま `127.0.0.1:9801` で受けます。手順は Mac と同じで、`./outing` の代わりに次のように実行します。

```shell
java -cp "target/stage/*" outing.Main away --home home=http://127.0.0.1:7801/acc --sstp 9801
```

仕様書には、`COMMUNICATE` のレスポンスに返事の `Script` が付くとは書かれていません。付かなければ、ソラマメは「お返事は、また今度ですね」と言って帰ります。

## 2 台で試す

それぞれの `--host` に、相手から届く自分のアドレスを書きます。

```shell
# 行き先（192.0.2.20）
./outing away --host 192.0.2.20 --home home=http://192.0.2.10:7801/acc
# 家（192.0.2.10）
./outing home --host 192.0.2.10 --away away=http://192.0.2.20:7802/acc
```

HTTP は暗号化せず、送信者も偽装できます。信頼できる LAN の中だけで試してください。

## 決めたこと

- **ACL と SSTP の対応:** `request` は `SEND`（体を借りて話す）、`inform` は `COMMUNICATE`（住人に話しかける）です。住人の返事は `inform` で戻します。
- **タグ:** 危ないものを消すのではなく、許可したもの（`\0` `\1` `\h` `\u` `\s[n]` `\n` `\n[half]` `\w1`〜`\w9` `\_w[ms]` `\e`）だけで組み立て直します。改行と制御文字も落とします。橋渡しエージェントは、受け取るときと返すときの両方で調べるので、よそで聞いた言葉は家に届くまでに 2 回調べられます。
- **記憶:** 新しい 3 回分の会話を言葉ごと覚え、それより古いものは回数だけにします。1 回分は 200 バイト弱までです。
- **見た目と人格:** 体は行き先のものを借りますが、名前と口調はモジュールの側にあり、台詞には必ず `【ソラマメ】` が付きます。
- **権限:** ソラマメが行き先でできるのは、そこの橋渡しエージェントと話すことと、家へ帰ることだけです。行き先は、このモジュールのハッシュだけを受け入れます。
- **帰れないとき:** 通信が途切れて家に届かないと、行き先に残ります。つながってから `b` を押すと、もう一度帰るように頼みます。家のプロセスを起動し直すと、記憶の無い新しいソラマメから始まります。

## まだ確かめていないこと

- 実際の SSP と Ourin では動かしていません。SSTP の受け側は模擬サーバーです。Ourin は、ソース（v0.4.0-beta と 01c295e）を読んで合わせました。
- 通信が途切れてから `b` で帰る流れは、まだ試していません。
- 移動の途中でプロセスが落ちた場合は、対象外です（jade の WASM のモジュールの制限です）。

## 作り直す

`ghost/build.sh` で `ghost.wasm` を作り直します。clang 18 と wasm-ld が要ります。`ghost/jade_agent.h` は kijuky/jade のもの、`ghost/acl.h` はその `counter.c` を元にしたもので、LGPL 2.1 です。

参考にした仕様は、[UKADOC の SSTP](https://ukagakadreamteam.github.io/ukadoc/manual/spec_sstp.html) です。
