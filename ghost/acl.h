// ACL メッセージの文字列表現を読み書きする、小さな関数です。
// kijuky/jade の counter.c (LGPL 2.1) の書き方を元にしています。
#pragma once
#include "jade_agent.h"

#define ROOM 65536

typedef struct {
  const char *at;
  unsigned length;
} text;

static const text nothing = {"", 0};

static char input[ROOM];
static char output[ROOM];
static unsigned used;

// 構造体の代入から、clang が呼びます
void *memcpy(void *to, const void *from, unsigned long length) {
  for (unsigned long i = 0; i < length; i++) ((char *)to)[i] = ((const char *)from)[i];
  return to;
}

static text word(const char *value) {
  unsigned length = 0;
  while (value[length]) length++;
  return (text){value, length};
}

static void put(text value) {
  for (unsigned i = 0; i < value.length && used < ROOM; i++) output[used++] = value.at[i];
}

static void say(const char *value) { put(word(value)); }

static void number(unsigned value) {
  char digits[12];
  unsigned at = sizeof digits;
  do {
    digits[--at] = '0' + value % 10;
    value /= 10;
  } while (value);
  put((text){digits + at, sizeof digits - at});
}

// 引用符の中に書きます
static void escaped(text value) {
  for (unsigned i = 0; i < value.length; i++) {
    if (value.at[i] == '"') say("\\");
    put((text){value.at + i, 1});
  }
}

static int blank(char c) { return c == ' ' || c == '\n' || c == '\t' || c == '\r'; }

// 式を 1 つ読み飛ばした位置です
static unsigned after(text from, unsigned at) {
  if (at >= from.length) return from.length;
  if (from.at[at] == '"') {
    for (at++; at < from.length && from.at[at] != '"'; at++)
      if (from.at[at] == '\\' && at + 1 < from.length && from.at[at + 1] == '"') at++;
    return at + 1;
  }
  if (from.at[at] == '(') {
    at++;
    while (at < from.length && from.at[at] != ')') at = blank(from.at[at]) ? at + 1 : after(from, at);
    return at + 1;
  }
  while (at < from.length && !blank(from.at[at]) && from.at[at] != ')' && from.at[at] != '(') at++;
  return at;
}

static char lower(char c) { return c >= 'A' && c <= 'Z' ? c + 'a' - 'A' : c; }

static int same(text left, text right) {
  if (left.length != right.length) return 0;
  for (unsigned i = 0; i < left.length; i++)
    if (lower(left.at[i]) != lower(right.at[i])) return 0;
  return 1;
}

static int starts(text value, const char *head) {
  text wanted = word(head);
  return value.length > wanted.length && same((text){value.at, wanted.length}, wanted);
}

// value のどこかに、part があるかどうかです
static int has(text value, const char *part) {
  text wanted = word(part);
  for (unsigned i = 0; i + wanted.length <= value.length; i++)
    if (same((text){value.at + i, wanted.length}, wanted)) return 1;
  return 0;
}

// (request :sender ... :content ...) の、一番外の項目の値です。無ければ長さは 0 です
static text slot(text expression, const char *name) {
  unsigned at = 1;
  int found = 0;
  while (at < expression.length && expression.at[at] != ')') {
    if (blank(expression.at[at])) {
      at++;
      continue;
    }
    unsigned end = after(expression, at);
    if (end > expression.length) end = expression.length;
    text item = {expression.at + at, end - at};
    if (found) return item;
    found = same(item, word(name));
    at = end;
  }
  return nothing;
}

// 引用符を外して、その場で詰めます。元の式は壊れるので、項目を全部取り出してから呼びます
static text plain(text value) {
  if (value.length < 2 || value.at[0] != '"') return value;
  char *to = (char *)value.at + 1;
  unsigned length = 0;
  for (unsigned i = 1; i + 1 < value.length; i++) {
    if (value.at[i] == '\\' && value.at[i + 1] == '"') i++;
    to[length++] = value.at[i];
  }
  return (text){to, length};
}

// agent-identifier の、プラットフォームの名前です
static text platform(text agent) {
  text name = plain(slot(agent, ":name"));
  for (unsigned i = 0; i < name.length; i++)
    if (name.at[i] == '@') return (text){name.at + i + 1, name.length - i - 1};
  return nothing;
}
