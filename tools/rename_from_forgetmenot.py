"""One-off rename of the forgetmenot copy to Amicorum (P1, 2026-12-11).

Run from the repository root: python -I tools/rename_from_forgetmenot.py (already run; kept as the record of the rename)
Identifiers become `amicorum`, user-visible text becomes `Amicorum`.
SPEC.md (inherited) gets only the identifier replacements; its prose keeps naming forgetmenot.
"""
import os
import re
import sys

ROOT = os.getcwd()

# Order matters: the specific forms first, then the general ones.
IDENTIFIERS = [
    ("com.hazia.forgetmenot", "com.hazia.amicorum"),
    ("com/hazia/forgetmenot", "com/hazia/amicorum"),
    ("ForgetmenotTheme", "AmicorumTheme"),
    ("forgetmenot://", "amicorum://"),
    ("forgetmenot-backup-", "amicorum-backup-"),
    ("forgetmenot_onboarding", "amicorum_onboarding"),
    ("forgetmenot_widget_data", "amicorum_widget_data"),
    ("ic_stat_forgetmenot", "ic_stat_amicorum"),
    ("-//forgetmenot//EN", "-//amicorum//EN"),
    ("@forgetmenot", "@amicorum"),
    ("forgetmenot/Foo.kt", "amicorum/Foo.kt"),
]
# Code only: on-screen text first, then log tags, then the remaining prose.
CODE_TEXT = [
    ('Text("forgetmenot"', 'Text("Amicorum"'),
    ('onNodeWithText("forgetmenot")', 'onNodeWithText("Amicorum")'),
    ('"forgetmenot"', '"amicorum"'),
]
KEEP = re.compile(r"forgetmenot-icon")  # a fact about where a colour was sampled; stays true

TEXT_EXT = {".kt", ".kts", ".gradle", ".xml", ".properties", ".pro", ".md", ".txt", ".json"}


def rename_text(text, code):
    for a, b in IDENTIFIERS:
        text = text.replace(a, b)
    if not code:
        return text
    for a, b in CODE_TEXT:
        text = text.replace(a, b)
    out = []
    for line in text.split("\n"):
        if not KEEP.search(line):
            line = line.replace("forgetmenot", "Amicorum")
        out.append(line)
    return "\n".join(out)


def main():
    changed = 0
    targets = [os.path.join(ROOT, "android")]
    for base in targets:
        for d, _, files in os.walk(base):
            if os.sep + "build" in d or os.sep + ".gradle" in d:
                continue
            for f in files:
                if os.path.splitext(f)[1] not in TEXT_EXT:
                    continue
                p = os.path.join(d, f)
                with open(p, "r", encoding="utf-8", newline="") as h:
                    old = h.read()
                new = rename_text(old, code=True)
                if new != old:
                    with open(p, "w", encoding="utf-8", newline="") as h:
                        h.write(new)
                    changed += 1
    spec = os.path.join(ROOT, "SPEC.md")
    if os.path.exists(spec):
        with open(spec, "r", encoding="utf-8", newline="") as h:
            old = h.read()
        new = rename_text(old, code=False)
        if new != old:
            with open(spec, "w", encoding="utf-8", newline="") as h:
                h.write(new)
            changed += 1
    # Directories and the one file whose name carries the old name.
    for kind in ("main", "test", "androidTest"):
        src = os.path.join(ROOT, "android", "app", "src", kind, "java", "com", "hazia", "forgetmenot")
        if os.path.isdir(src):
            os.rename(src, os.path.join(os.path.dirname(src), "amicorum"))
    icon = os.path.join(ROOT, "android", "app", "src", "main", "res", "drawable", "ic_stat_forgetmenot.xml")
    if os.path.exists(icon):
        os.rename(icon, os.path.join(os.path.dirname(icon), "ic_stat_amicorum.xml"))
    print("files changed:", changed)


if __name__ == "__main__":
    sys.exit(main())
