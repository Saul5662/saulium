#!/usr/bin/env python3
"""Rename the browser to Saulium in every user-visible string, keeping translations.

Run after applying the patch series, on each new Chromium version:

    python3 tools/rebrand/rebrand.py ~/chromium/src

Why a script and not a patch: the result touches ~1300 .xtb translation files
(a 92 MB patch) and would conflict on every upgrade, while the script re-applies
cleanly to any version. It is idempotent; a second run changes nothing.

A grit translation is keyed by a hash of its English text, so editing the
English alone silently drops every locale back to English. For each top-level
.grd this:
  1. parses it with grit and records every message's ID,
  2. rewrites the text of each <message> in the .grd and its nested <part>s,
  3. re-parses and pairs old and new IDs by message order,
  4. moves each translation in the grd's .xtb files to its new ID, applying the
     same rewrite to the translated text.
A second pass replaces the name where a translation spells it in another script
(Hindi/Nepali/Marathi क्रोम, Urdu کروم), as whole words only.

Kept as is (not this browser, or required attribution): Chrome Web Store,
Chrome Enterprise, Chrome Root Store/Program, Chrome OS, Chrome Remote Desktop,
chrome:// URLs (lowercase, never matched), "the Chromium open source project",
"The Chromium Authors", "The Chromium Projects". Only message text changes:
desc attributes, comments and code are untouched. google_chrome_* bundles are
skipped; they are only built for Google-branded Chrome.
"""
import os
import re
import sys

NAME = "Saulium"
PROTECTED_RE = re.compile("|".join([
    r"Chrome Web Store", r"Chrome Webstore", r"Chrome Enterprise",
    r"Chrome Root (?:Store|Program)", r"Chrome OS", r"Chrome Remote Desktop",
    r"Chromium open source project", r"Chromium Authors", r"Chromium Projects",
    r"Chromium project",
]))
SUBS = [(re.compile(rf"\b{w}\b"), NAME)
        for w in (r"Google Chrome", r"Chromium", r"Chrome", r"Ultimatum")]
DEV = r"\u0900-\u097F"
SCRIPT_SUBS = [
    (re.compile(rf"क्रोमियम(?![{DEV}])"), NAME),
    (re.compile(rf"क्रोम(?![{DEV}])"), NAME),  # not क्रोमबुक (Chromebook)
    (re.compile(r"کروم(?![\u0600-\u06FF\u200c])"), NAME),  # not کروم‌بوک
]
MESSAGE_RE = re.compile(r"(<message\b[^>]*>)(.*?)(</message>)", re.S)
XTB_RE = re.compile(r'<translation id="(\d+)"([^>]*)>(.*?)</translation>', re.S)
PART_RE = re.compile(r'<part\s+file="([^"]+)"')
XTB_FILE_RE = re.compile(r'<file\s+path="([^"]+\.xtb)"')
GRD_ROOTS = ["chrome", "components", "ui", "extensions", "content"]
SKIP_PARTS = ("google_chrome", "/test/", "testdata", "_test", "unittest")


# The About screen's copyright notice. Upstream names Google LLC even in
# Chromium builds; the code's copyright holder is The Chromium Authors (see
# every LICENSE header). English: only right before ". All rights reserved".
COPYRIGHT_EN = re.compile(r"Google LLC(?=\. All rights reserved)")
# Translations translate "All rights reserved", so instead require the notice's
# year placeholder; "Google LLC" itself is never translated.
COPYRIGHT_YEAR_PH = re.compile(r'<ph name="(?:YEAR|year)"')
HOLDER = "The Chromium Authors"


def rebrand(text, translation=False):
    masks = []

    def mask(m):
        masks.append(m.group(0))
        return f"\x00{len(masks) - 1}\x00"

    out = PROTECTED_RE.sub(mask, text)
    for rx, rep in SUBS:
        out = rx.sub(rep, out)
    out = COPYRIGHT_EN.sub(HOLDER, out)
    if translation and COPYRIGHT_YEAR_PH.search(out):
        out = out.replace("Google LLC", HOLDER)
    return re.sub(r"\x00(\d+)\x00", lambda m: masks[int(m.group(1))], out)


class AnyDefines(dict):
    """Every build variable is defined (as False). Only message IDs matter and
    Preorder() visits messages in every <if> branch, so values do not."""

    def __contains__(self, key):
        return True

    def __getitem__(self, key):
        return dict.get(self, key, False)


def message_ids(grd):
    from grit import grd_reader
    from grit.node import message as message_node
    # Non-empty: grd_reader skips SetDefines for a falsy mapping.
    root = grd_reader.Parse(grd, debug=False, defines=AnyDefines(_any=False))
    return [n.GetCliques()[0].GetId()
            for n in root.Preorder() if isinstance(n, message_node.MessageNode)]


def source_files(path, seen=None):
    """The file and every <part> it includes, recursively (parts nest)."""
    seen = seen if seen is not None else []
    if path in seen or not os.path.exists(path):
        return seen
    seen.append(path)
    for m in PART_RE.finditer(open(path, encoding="utf-8").read()):
        source_files(os.path.normpath(os.path.join(os.path.dirname(path), m.group(1))), seen)
    return seen


def rewrite_sources(files):
    changed = 0
    for f in files:
        src = open(f, encoding="utf-8").read()
        new = MESSAGE_RE.sub(lambda m: m.group(1) + rebrand(m.group(2)) + m.group(3), src)
        if new != src:
            changed += 1
            open(f, "w", encoding="utf-8").write(new)
    return changed


def rewrite_xtbs(grd, idmap):
    moved = 0
    for rel in XTB_FILE_RE.findall(open(grd, encoding="utf-8").read()):
        path = os.path.normpath(os.path.join(os.path.dirname(grd), rel))
        if not os.path.exists(path):
            continue
        src = open(path, encoding="utf-8").read()
        present = {m.group(1) for m in XTB_RE.finditer(src)}
        seen = set()

        def fix(m):
            nonlocal moved
            old, attrs, body = m.groups()
            new = idmap.get(old, old)
            if new in seen:
                return ""  # two messages now share one text: keep the first
            if new != old and new in present and new not in idmap:
                return ""  # a translation for the new text already exists
            seen.add(new)
            if new != old:
                moved += 1
                body = rebrand(body, translation=True)
            return f'<translation id="{new}"{attrs}>{body}</translation>'

        out = XTB_RE.sub(fix, src)
        if out != src:
            open(path, "w", encoding="utf-8").write(out)
    return moved


def find_grds(src):
    for top in GRD_ROOTS:
        for dirpath, _, names in os.walk(os.path.join(src, top)):
            for n in names:
                p = os.path.join(dirpath, n)
                if n.endswith(".grd") and not any(s in p for s in SKIP_PARTS):
                    yield p


def script_pass(src):
    n = 0
    for top in GRD_ROOTS:
        for dirpath, _, names in os.walk(os.path.join(src, top)):
            for name in names:
                if not name.endswith(".xtb") or "google_chrome" in name:
                    continue
                p = os.path.join(dirpath, name)
                text = open(p, encoding="utf-8").read()
                out = text
                for rx, rep in SCRIPT_SUBS:
                    out = rx.sub(rep, out)
                if out != text:
                    n += sum(len(rx.findall(text)) for rx, _ in SCRIPT_SUBS)
                    open(p, "w", encoding="utf-8").write(out)
    return n


def self_test():
    cases = {
        "Welcome to Chrome": "Welcome to Saulium",
        "Get it from the Chrome Web Store": "Get it from the Chrome Web Store",
        "Chromium is made possible by the Chromium open source project":
            "Saulium is made possible by the Chromium open source project",
        "Open chrome://settings in Google Chrome": "Open chrome://settings in Saulium",
        "Your Chromebook runs ChromeOS": "Your Chromebook runs ChromeOS",
        "Chrome's settings": "Saulium's settings",
        'Copyright <ph name="YEAR">{0}</ph> Google LLC. All rights reserved.':
            'Copyright <ph name="YEAR">{0}</ph> The Chromium Authors. All rights reserved.',
        "Google LLC privacy policy": "Google LLC privacy policy",
    }
    for given, want in cases.items():
        assert rebrand(given) == want, (given, rebrand(given))
    assert rebrand('Copyright <ph name="YEAR"/> Google LLC. Alle Rechte vorbehalten.',
                   translation=True) == \
        'Copyright <ph name="YEAR"/> The Chromium Authors. Alle Rechte vorbehalten.'
    assert rebrand("Von Google LLC bereitgestellt", translation=True) == \
        "Von Google LLC bereitgestellt"
    assert SCRIPT_SUBS[1][0].sub("S", "क्रोमबुक") == "क्रोमबुक"
    assert SCRIPT_SUBS[2][0].sub("S", "کروم\u200cبوک") == "کروم\u200cبوک"


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    src = os.path.abspath(os.path.expanduser(sys.argv[1]))
    sys.path.insert(0, os.path.join(src, "tools/grit"))
    self_test()
    total_msgs = total_moved = 0
    for grd in sorted(find_grds(src)):
        rel = os.path.relpath(grd, src)
        try:
            before = message_ids(grd)
        except Exception as e:  # resource-only bundles that grit cannot parse bare
            if "<message" in open(grd, encoding="utf-8").read():
                print(f"ERROR {rel}: cannot parse, its strings were NOT rebranded: {e}")
            continue
        if not rewrite_sources(source_files(grd)):
            continue
        after = message_ids(grd)
        if len(after) != len(before):
            sys.exit(f"ERROR {rel}: message count changed {len(before)} -> {len(after)}")
        idmap = {o: n for o, n in zip(before, after) if o != n}
        moved = rewrite_xtbs(grd, idmap)
        total_msgs += len(idmap)
        total_moved += moved
        print(f"{rel}: {len(idmap)} messages, {moved} translations")
    print(f"{total_msgs} messages, {total_moved} translations moved, "
          f"{script_pass(src)} non-Latin spellings replaced")


if __name__ == "__main__":
    main()
