#!/usr/bin/env python3
"""마크다운 문서의 장(##)과 절(###)로 클릭해서 이동하는 목차를 만든다.

목차는 <!-- toc --> 와 <!-- /toc --> 사이에 쓴다. 두 표시가 없으면 첫 # 제목 바로 아래에 넣는다.
앵커는 GitHub 의 규칙(github-slugger)을 따른다.

    python3 scripts/docs/toc.py docs/design/campaign/campaign_구조와_동작_설계.md
    python3 scripts/docs/toc.py --check docs/design/*/*_구조와_동작_설계.md
"""
import argparse
import re
import sys
import unicodedata
from pathlib import Path

START, END = "<!-- toc -->", "<!-- /toc -->"
HEADING = re.compile(r"^(#{2,3})\s+(.+?)\s*#*\s*$")
FENCE = re.compile(r"^\s*(```|~~~)")


def plain(text):
    # 링크는 글자만 남기고 강조와 코드 표시는 떼어 렌더된 제목의 글자를 만든다.
    text = re.sub(r"!?\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"<[^>]+>", "", text)
    return text.replace("`", "").replace("**", "").replace("__", "")


def slug(text):
    # 글자, 결합 문자, 숫자, 밑줄, 공백, 하이픈만 남기고 공백을 하이픈으로 바꾼다.
    kept = "".join(
        ch for ch in plain(text).lower()
        if ch in " -_" or unicodedata.category(ch)[0] in "LMN"
    )
    return kept.replace(" ", "-")


def headings(lines):
    fenced = False
    for line in lines:
        if FENCE.match(line):
            fenced = not fenced
            continue
        if fenced:
            continue
        m = HEADING.match(line)
        if m:
            yield len(m.group(1)), m.group(2)


def build(lines):
    seen = {}
    out = [START]
    for level, title in headings(lines):
        base = slug(title)
        n = seen.get(base, 0)
        seen[base] = n + 1
        anchor = base if n == 0 else f"{base}-{n}"
        indent = "  " * (level - 2)
        out.append(f"{indent}- [{plain(title)}](#{anchor})")
    out.append(END)
    return out


def apply(text):
    lines = text.split("\n")
    body = lines
    if START in lines and END in lines:
        s, e = lines.index(START), lines.index(END)
        body = lines[:s] + lines[e + 1:]
    toc = build(body)
    if START in lines and END in lines:
        s, e = lines.index(START), lines.index(END)
        return "\n".join(lines[:s] + toc + lines[e + 1:])
    first = next(i for i, line in enumerate(lines) if line.startswith("# "))
    rest = lines[first + 1:]
    if rest and rest[0] == "":
        rest = rest[1:]
    return "\n".join(lines[:first + 1] + [""] + toc + [""] + rest)


def main():
    parser = argparse.ArgumentParser(description="마크다운 문서의 목차를 만든다")
    parser.add_argument("--check", action="store_true", help="목차가 제목과 어긋나면 실패한다")
    parser.add_argument("files", nargs="+")
    args = parser.parse_args()
    stale = []
    for name in args.files:
        path = Path(name)
        text = path.read_text(encoding="utf-8")
        new = apply(text)
        if new == text:
            continue
        if args.check:
            stale.append(name)
        else:
            path.write_text(new, encoding="utf-8")
            print(f"목차를 고쳤다: {name}")
    if stale:
        print("목차가 제목과 어긋난다. scripts/docs/toc.py 로 다시 만든다:", *stale, sep="\n  ")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
