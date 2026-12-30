# ゴーストのお出かけ

小さなゴースト「ソラマメ」が、記憶を持ったまま別のプラットフォームへ出かけ、そこのゴーストと話し、思い出を持って帰る試作です。Zulip か Discord に住まわせて、手元のデスクトップへ出かけさせることもできます。

- **頭脳:** WebAssembly のエージェントです（`ghost/ghost.c`）。移動には、[jade の WASM のモジュール](https://github.com/kijuky/jade/wiki/WASM-のエージェント)をそのまま使います。jade のソースは変えていません。
- **PC の間:** FIPA ACL です。家はオリジナルの JADE、行き先は jade-on-zio で動きます。
- **PC の中:** 橋渡しエージェントが、話す場所につなぎます。デスクトップなら `127.0.0.1` のベースウェアと SSTP で、チャットなら Zulip か Discord の API で話します。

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

2 台の間は、相互 TLS でつなぎます。通信を暗号化し、証明書を渡し合った相手としかつながりません。

まず、それぞれで鍵と証明書を作ります。

```shell
# 行き先（192.0.2.20）
./outing certificate --tls tls --name away
# 家（192.0.2.10）
./outing certificate --tls tls --name home
```

できた `tls/away.crt` を家の `tls/trusted/` に、`tls/home.crt` を行き先の `tls/trusted/` に置きます。`.crt` は秘密ではありませんが、すり替えられていないことを、作ったときに表示した SHA-256 で確かめます（`keytool -printcert -file tls/away.crt`）。`tls/own.p12` は秘密の鍵なので、渡しません。

次に、`--host` に相手から届く自分のアドレスを書いて起動します。相手のアドレスは `https://` で書きます。

```shell
# 行き先
./outing away --host 192.0.2.20 --home home=https://192.0.2.10:7801/acc --tls tls
# 家
./outing home --host 192.0.2.10 --away away=https://192.0.2.20:7802/acc --tls tls
```

- 相手を外すときは、`trusted` から証明書を消して起動し直します。
- 証明書で確かめるのは、つないできた相手です。その相手が、メッセージの送信者の名前を偽ることまでは防げません。信頼する相手の証明書だけを置いてください。
- `--tls` を付けなければ HTTP です。暗号化せず、だれでもつなげるので、1 台の中だけで使ってください。

## Zulip か Discord に住まわせる

普段はチャットで話し、頼まれるとデスクトップへ出かけます。留守の間は代わりに「お出かけ中です」と答え、帰ると同じ場所で土産話をします。

```mermaid
flowchart LR
    Z[Zulip か Discord] <-->|こちらから接続| B[橋渡しエージェント]
    subgraph D[Docker のホスト]
        B <--> S[ソラマメの家（JADE）]
        S --- V[(記憶)]
    end
    S <-->|移動| A[行き先（jade-on-zio）]
    subgraph P[手元の PC]
        A <-->|SSTP| O[Ourin か SSP]
    end
```

### 1. ボットを作る

**Zulip:** 個人設定の「ボット」で新しいボットを追加し、種類は「汎用ボット」（Generic bot）にします。話したいチャンネルに参加させ、メールアドレスと API キーを控えます。

**Discord:** [開発者ページ](https://discord.com/developers/applications)でアプリを作ります。

1. **Bot** のページで **Reset Token** を押し、トークンを控えます。特権の Intent は、オフのままで動きます。
2. **Installation** のページで、Guild Install のスコープに `bot` を、権限に **View Channels** と **Send Messages** だけを選びます。
3. そのページの Install Link を開き、自分のサーバーに追加します。サーバーは、Discord のアプリの「サーバーを追加」で作れます。

### 2. 家を起動する

```shell
cp .env.example .env   # 値を書き換えます
mkdir -p secrets tls
docker compose build
docker compose run --rm certificate
docker compose up -d
```

`up` の前に、「2 台で試す」と同じように、行き先と証明書を渡し合います。

- `OUTING_HOST` には、コンテナーのアドレスではなく、**ホストの LAN のアドレス**を書きます。違うと、出かけたゴーストが帰れません。
- 鍵は、`.env` に書く代わりに、`secrets/zulip-key` か `secrets/discord-token` に値だけを書いても渡せます。コンテナーは UID 1000 で動くので、`secrets` は読める権限に、`tls` は書ける権限にしてください。
- 最初のビルドは、jade の取得とビルドも行うので時間がかかります。

### 3. 手元の PC を行き先にする

```shell
./outing away --host 192.0.2.20 --home home=https://192.0.2.10:7801/acc --tls tls
```

### 話しかけ方

1 対 1 のメッセージか、チャンネルでのメンションに答えます。

| 言葉 | すること |
|---|---|
| お出かけして、行ってらっしゃい | 出かけます |
| 思い出を聞かせて、お土産は？ | 覚えている会話を話します |
| 帰っておいで | 行き先に残っているとき、もう一度帰るよう声をかけます |
| 迎えに行く | 行き先が止まって返事が無いとき、出かける前の記憶で戻ってきます |

`OUTING_EVERY` に分を書くと、言われなくても出かけます。

### チャットで決めたこと

- **ボット同士の答え合いを防ぎます。** 自分とほかのボットの発言、Webhook、全員あてのメンションには反応しません。見分けられなくても、1 つの場所で答えるのは 1 分に 10 回までです。
- **だれも呼び出しません。** よそで聞いた言葉の `@`、`[`、`://` は全角にします。Discord では、`allowed_mentions` も空にします。
- **切れたらつなぎ直します。** Zulip は、イベントのキューが期限切れ（デフォルトは 10 分）なら登録し直します。Discord は、続きから再開（Resume）します。どちらも、送信の上限（429）に当たったら、言われた時間だけ待ちます。
- **Discord の普通の発言にも答えさせるとき**は、開発者ページで Message Content Intent をオンにし、`OUTING_DISCORD_HEAR=all` にします。
- **逆向きもできます。** `./outing away --chat zulip --place channel/雑談/ゴースト ...` で、チャットを行き先にできます。ソラマメが話しかけ、次にメンションで答えた人の言葉を覚えて帰ります。

## 決めたこと

- **ACL と SSTP の対応:** `request` は `SEND`（体を借りて話す）、`inform` は `COMMUNICATE`（住人に話しかける）です。住人の返事は `inform` で戻します。
- **タグ:** 危ないものを消すのではなく、許可したもの（`\0` `\1` `\h` `\u` `\s[n]` `\n` `\n[half]` `\w1`〜`\w9` `\_w[ms]` `\e`）だけで組み立て直します。改行と制御文字も落とします。橋渡しエージェントは、受け取るときと返すときの両方で調べるので、よそで聞いた言葉は家に届くまでに 2 回調べられます。
- **記憶:** 新しい 3 回分の会話を言葉ごと覚え、それより古いものは回数だけにします。1 回分は 200 バイト弱までです。
- **見た目と人格:** 体は行き先のものを借りますが、名前と口調はモジュールの側にあり、台詞には必ず `【ソラマメ】` が付きます。
- **権限:** ソラマメが行き先でできるのは、そこの橋渡しエージェントと、自分の家の戸口（`door`）と話すこと、家へ帰ることだけです。行き先は、このモジュールのハッシュだけを受け入れます。
- **居るのは 1 か所だけ:** 出かけるときに、記憶と「外出中」の印を家に預けます（`--diary`）。留守の間に家を起動し直しても、2 人目は作りません。
- **相互 TLS:** 証明書は自己署名で、相手の証明書そのものを信頼します。ホスト名は照合しないので、アドレスが変わっても作り直しは要りません。どちらかだけが HTTPS の設定では、起動しません。
- **帰れないとき:** 家に届かないと、行き先に残ります。つながってから呼ぶと（チャットでは「帰っておいで」、端末では `b`）、もう一度帰ります。

## まだ確かめていないこと

- 実際の SSP、Ourin、Zulip、Discord では動かしていません。どれも、公式の仕様に合わせた模擬サーバーで試しました。Ourin は、ソース（v0.4.0-beta と 01c295e）も読んで合わせました。
- 移動している最中にプロセスが落ちると、ゴーストが失われることがあります（jade の WASM のモジュールの制限です）。「迎えに行く」で、出かける前の記憶から戻せます。

## 作り直す

`ghost/build.sh` で `ghost.wasm` を作り直します。clang 18 と wasm-ld が要ります。モジュールを変えるとハッシュも変わるので、家と行き先の両方を新しくします。

## ライセンス

[Apache License 2.0](LICENSE) です。実行に使う [kijuky/jade](https://github.com/kijuky/jade) の jar は LGPL 2.1 で、リポジトリには入れず、ビルドのときに取得します。Docker のイメージには入るので、イメージを配るときは LGPL 2.1 の条件にも従います。

参考にした仕様は、[UKADOC の SSTP](https://ukagakadreamteam.github.io/ukadoc/manual/spec_sstp.html)、[Zulip の API](https://zulip.com/api/real-time-events)、[Discord の Gateway](https://docs.discord.com/developers/events/gateway) です。
