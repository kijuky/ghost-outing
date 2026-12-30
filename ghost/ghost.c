// お出かけするゴースト「ソラマメ」の頭脳です。
//
// 話す相手は ACL だけで、SSTP も Zulip も知りません。表示と会話は、その場の
// 橋渡しエージェント (bridge) に頼みます。
//
//   go <受け入れエージェントの agent-identifier>   出かけます。帰ったら、頼んだ相手に back を返します
//   come-back                                      coming と答えます。帰れずに残っていれば、もう一度帰ります
//   chat <言葉>                                    家に居るときの、おしゃべりです
#include "acl.h"

#define NAME "ソラマメ"

// 移動で運ぶのは、kept だけです。名前と口調はモジュールの側にあるので、体を借りても変わりません
#define AGENT 512
#define RECENT 3
#define PLACE 48
#define HOST_NAME 48
#define WORDS 192
#define ERRAND 64
#define FORMAT 2

typedef struct {
  char place[PLACE];
  char host[HOST_NAME];
  char words[WORDS];
} memory;

enum { HOME, LEAVING, GOING, GREETING, TALKING, PARTING, RETURNING, TELLING, STRANDED, STEPS };

static struct {
  unsigned format;
  unsigned step;
  unsigned outings;
  unsigned friends;  // 話せた回数です
  unsigned faded;    // 言葉を忘れた思い出の数です
  unsigned count;    // recent のうち、使っている数です。新しいものほど後ろです
  memory recent[RECENT];
  char dock[AGENT];    // 家の受け入れエージェントです
  char target[AGENT];  // 行き先の受け入れエージェントです
  char asker[AGENT];   // お出かけを頼んだ相手です
  char errand[ERRAND];  // 頼まれたときの会話の番号です
  unsigned chats;       // 家でおしゃべりした数です
} kept;

static char self[AGENT];

// 文字の途中で切らずに写します。必ず 0 で終わります
static void keep(char *to, unsigned room, text from) {
  unsigned length = from.length;
  if (length > room - 1) {
    length = room - 1;
    while (length && (from.at[length] & 0xC0) == 0x80) length--;
  }
  for (unsigned i = 0; i < length; i++) to[i] = from.at[i];
  for (unsigned i = length; i < room; i++) to[i] = 0;
}

// 切ると意味の無くなるもの（agent-identifier）は、入らなければ断ります
static int keep_whole(char *to, unsigned room, text from) {
  if (!from.length || from.length >= room) return 0;
  keep(to, room, from);
  return 1;
}

static text own(void) {
  unsigned length = host_self(self, sizeof self);
  return length <= sizeof self ? (text){self, length} : nothing;
}

static text here(void) { return platform(own()); }

static int at_home(void) { return same(here(), platform(word(kept.dock))); }

// ---- 思い出 ----

// 新しい 3 つは言葉ごと覚えています。4 つ目からは、一番古いものの言葉を忘れて、数だけにします
static void remember(text host, text words) {
  kept.friends++;
  if (kept.count == RECENT) {
    for (unsigned i = 1; i < RECENT; i++) kept.recent[i - 1] = kept.recent[i];
    kept.count--;
    kept.faded++;
  }
  memory *fresh = &kept.recent[kept.count++];
  keep(fresh->place, PLACE, here());
  keep(fresh->host, HOST_NAME, host);
  keep(fresh->words, WORDS, words);
}

static const memory *last_here(void) {
  for (unsigned i = kept.count; i; i--)
    if (same(word(kept.recent[i - 1].place), here())) return &kept.recent[i - 1];
  return 0;
}

static void called(const memory *it) {
  if (it->host[0]) {
    say(it->host);
    say("さん");
  } else {
    say("そこの子");
  }
}

// ---- 橋渡しエージェントに頼む ----

// 家を出るときと帰ったときに、家の橋渡し役へ、今の記憶を預けます
static void hand_over(const char *step) {
  static const char digits[] = "0123456789abcdef";
  say(":X-Ghost-Step ");
  say(step);
  say(" :X-Ghost-State ");
  for (unsigned i = 0; i < sizeof kept; i++) {
    unsigned char byte = ((const unsigned char *)&kept)[i];
    char pair[2] = {digits[byte >> 4], digits[byte & 15]};
    put((text){pair, 2});
  }
  say(" ");
}

static void to_bridge_with(const char *performative, const char *step) {
  used = 0;
  say("(");
  say(performative);
  say(" :receiver (set (agent-identifier :name bridge@");
  put(here());
  say(")) :X-Ghost-Name \"" NAME "\" :conversation-id ");
  // 返事が、今の場面のものかどうかを確かめるための番号です
  say("outing-");
  number(kept.outings);
  say("-");
  number(kept.step);
  say(" ");
  if (step) hand_over(step);
  say(":content \"");
}

static void to_bridge(const char *performative) { to_bridge_with(performative, 0); }

static void advance(text host, text words);

static void send_bridge(void) {
  say("\")");
  // 橋渡し役と話せない所でも、止まらずに先へ進みます
  if (host_send(output, used)) advance(nothing, nothing);
}

static void leave(void) {
  kept.step = LEAVING;
  to_bridge_with("request", "leaving");
  say("\\0\\s[0]ちょっと、よその様子を見てきますね。\\e");
  send_bridge();
}

static void greet(void) {
  kept.step = GREETING;
  to_bridge("request");
  say("\\0\\s[0]おじゃまします。\\w5");
  put(platform(word(kept.dock)));
  say("から来た、" NAME "です。\\e");
  send_bridge();
}

static void talk(void) {
  kept.step = TALKING;
  to_bridge("inform");
  const memory *before = last_here();
  if (before) {
    say("また来ました。この前は「");
    escaped(word(before->words));
    say("」と教えてくれましたよね。");
  } else {
    say("はじめまして、" NAME "です。ここは、どんな所ですか？");
  }
  send_bridge();
}

static void part(int answered) {
  kept.step = PARTING;
  to_bridge("request");
  say(answered ? "\\0\\s[5]ふむふむ。\\w5忘れないうちに、帰って話してきます。\\e"
               : "\\0\\s[0]お返事は、また今度ですね。\\w5おじゃましました。\\e");
  send_bridge();
}

static void tell(int went) {
  const memory *newest = kept.count ? &kept.recent[kept.count - 1] : 0;
  kept.step = TELLING;
  to_bridge_with("request", "back");
  if (!went) {
    say("\\0\\s[0]行き先に入れてもらえなかったので、\\w5今日は家にいます。\\e");
  } else if (!newest) {
    say("\\0\\s[0]ただいま。\\w5誰とも話せませんでしたが、散歩にはなりました。\\e");
  } else {
    say("\\0\\s[5]ただいま！\\w5\\n");
    say(newest->place);
    say("で、");
    called(newest);
    say("と話しました。\\n「");
    escaped(word(newest->words));
    say("」だそうです。\\w9\\n話せたのは、これで");
    number(kept.friends);
    say("回目です。");
    if (kept.faded) say("昔の分は、言葉までは思い出せませんけど。");
    say("\\e");
  }
  send_bridge();
}

// conversation の話として、to に答えます
static void answer(text to, text conversation, const char *performative) {
  used = 0;
  say("(");
  say(performative);
  say(" :receiver (set ");
  put(to);
  say(") :conversation-id \"");
  escaped(conversation);
  say("\" :content \"");
}

static void finish(void) {
  say("\")");
  host_send(output, used);
}

static void report(void) {
  answer(word(kept.asker), word(kept.errand), "inform");
  say("back outings=");
  number(kept.outings);
  say(" talks=");
  number(kept.friends);
  say(" recent=");
  number(kept.count);
  say(" faded=");
  number(kept.faded);
  finish();
}

// ---- 家でのおしゃべり ----

static void recall(void) {
  if (!kept.count) {
    say("まだ、よその子と話したことがないんです。「お出かけして」と言ってもらえたら、行ってきますよ。");
    return;
  }
  for (unsigned i = kept.count; i; i--) {
    const memory *it = &kept.recent[i - 1];
    say(it->place);
    say("で、");
    called(it);
    say("が「");
    escaped(word(it->words));
    say("」と言っていました。\\n");
  }
  if (kept.faded) {
    say("その前にも");
    number(kept.faded);
    say("回話しましたが、言葉までは思い出せません。");
  }
}

static void chat(text to, text conversation, text speaker, text words) {
  kept.chats++;
  answer(to, conversation, "inform");
  if (kept.step != HOME) {
    say("今、出かける支度をしているところです。");
  } else if (has(words, "思い出") || has(words, "土産") || has(words, "みやげ")) {
    recall();
  } else if (has(words, "こんにち") || has(words, "おはよう") || has(words, "こんばん")) {
    say("こんにちは、");
    escaped(speaker);
    say("さん。" NAME "はここに居ますよ。");
  } else if (has(words, "だれ") || has(words, "誰") || has(words, "名前")) {
    say(NAME "です。よそのゴーストに会いに行くのが好きです。");
  } else {
    switch (kept.chats % 3) {
      case 0: say("なるほど、覚えて…おけるかは、ちょっと自信がありません。"); break;
      case 1: say("ふむふむ。よその子にも聞いてみたいお話ですね。"); break;
      default: say("そうなんですね。\\n「お出かけして」と言ってもらえたら、見てきますよ。");
    }
  }
  finish();
}

static void home_again(void) {
  kept.step = RETURNING;
  if (host_move(kept.dock, word(kept.dock).length)) kept.step = STRANDED;
}

// 橋渡し役が済ませたので、次の場面に移ります。host と words は、話した相手とその言葉です
static void advance(text host, text words) {
  switch (kept.step) {
    case LEAVING:
      kept.step = GOING;
      if (host_move(kept.target, word(kept.target).length)) tell(0);
      break;
    case GREETING:
      talk();
      break;
    case TALKING:
      if (words.length) remember(host, words);
      part(words.length != 0);
      break;
    case PARTING:
      home_again();
      break;
    case TELLING:
      kept.step = HOME;
      report();
      break;
  }
}

static int is_answer(text conversation) {
  used = 0;
  say("outing-");
  number(kept.outings);
  say("-");
  number(kept.step);
  return same(conversation, (text){output, used});
}

EXPORT("alloc") char *alloc(unsigned length) { return length <= ROOM ? input : 0; }

static int ends(const char *value, unsigned room) { return value[room - 1] == 0; }

// 状態は、家の外で書き換えられます。形が違えば使いません
static int is_fine(void) {
  int fine = kept.format == FORMAT && kept.step < STEPS && kept.count <= RECENT;
  fine = fine && ends(kept.dock, AGENT) && ends(kept.target, AGENT) && ends(kept.asker, AGENT) &&
         ends(kept.errand, ERRAND);
  for (unsigned i = 0; i < RECENT; i++)
    fine = fine && ends(kept.recent[i].place, PLACE) && ends(kept.recent[i].host, HOST_NAME) &&
           ends(kept.recent[i].words, WORDS);
  return fine;
}

static int digit(char c) {
  return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
}

// 引数の 1 行目は、家の受け入れエージェントです。2 行目があれば、前に預けた記憶です
EXPORT("start") void start(const char *data, unsigned length) {
  unsigned line = 0;
  while (line < length && data[line] != '\n') line++;
  if (length - line == 1 + 2 * sizeof kept) {
    for (unsigned i = 0; i < sizeof kept; i++) {
      int high = digit(data[line + 1 + 2 * i]), low = digit(data[line + 2 + 2 * i]);
      if (high < 0 || low < 0) __builtin_trap();
      ((unsigned char *)&kept)[i] = high << 4 | low;
    }
    if (!is_fine()) __builtin_trap();
  } else if (line != length) {
    __builtin_trap();
  }
  kept.format = FORMAT;
  kept.step = HOME;
  if (!keep_whole(kept.dock, AGENT, (text){data, line})) __builtin_trap();
}

EXPORT("save") void save(void) { host_state((const char *)&kept, sizeof kept); }

EXPORT("resume") void resume(const char *data, unsigned length) {
  if (length != sizeof kept) __builtin_trap();
  for (unsigned i = 0; i < length; i++) ((char *)&kept)[i] = data[i];
  if (!is_fine()) __builtin_trap();
  if (at_home()) tell(1);
  else greet();
}

EXPORT("receive") void receive(const char *data, unsigned length) {
  text message = {data, length};
  text performative = {data + 1, after(message, 1) - 1};
  text sender = slot(message, ":sender");
  text protocol = slot(message, ":protocol");
  text conversation = slot(message, ":conversation-id");
  text host = slot(message, ":X-Ghost-Name");
  text content = slot(message, ":content");
  protocol = plain(protocol);
  conversation = plain(conversation);
  host = plain(host);
  content = plain(content);
  if (same(protocol, word("wasm-mobility-1"))) {
    // 移動できませんでした
    if (kept.step == GOING) tell(0);
    else if (kept.step == RETURNING) kept.step = STRANDED;
    return;
  }
  // 橋渡し役と AMS のほかは、場面を進められません。どちらも、今いるプラットフォームのものです
  if (same(platform(sender), here()) && is_answer(conversation)) {
    int spoken = same(performative, word("inform"));
    advance(host, spoken ? content : nothing);
  } else if (same(content, word("come-back")) && same(platform(sender), platform(word(kept.dock)))) {
    if (at_home()) return;
    answer(sender, conversation, "agree");
    say("coming");
    finish();
    if (kept.step == STRANDED) home_again();
  } else if (!at_home() || !same(platform(sender), here())) {
    return;
  } else if (starts(content, "chat ")) {
    chat(sender, conversation, host, (text){content.at + 5, content.length - 5});
  } else if (starts(content, "go ")) {
    if (kept.step != HOME || !keep_whole(kept.asker, AGENT, sender) ||
        !keep_whole(kept.target, AGENT, (text){content.at + 3, content.length - 3})) {
      answer(sender, conversation, "refuse");
      say("busy");
      finish();
      return;
    }
    keep(kept.errand, ERRAND, conversation);
    kept.outings++;
    leave();
  }
}
