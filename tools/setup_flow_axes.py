"""Score the first-run encryption setup options on the owner's eight axes (2026-12-11) and keep the Pareto front.

    python -I tools/setup_flow_axes.py            # writes design/setup-flow-scores-2026-12-11.json, prints a summary

No weights: an option stays when no other option is at least as good on every axis and better on one.
Every constant below says where it comes from: MEASURED (on the test phones), STUDY (a published figure),
PORTED (another project's rule, path given), or ASSUMED (a modelling choice, stated so it can be argued with).

Options (one value from each):
  min_len    12 | 16 | 20     length-only minimum, plus a blocklist in every option (NIST SP 800-63B-4 SHALL)
  kdf        Argon2id memory MiB x passes, parallelism 1
  check      how setup checks the recovery key: none | checkbox ("I saved it") | last4 (type the last group) | full
  container  sheet (dismissable, as forgetmenot's OnboardingSheet) | sheet_locked (cannot be swiped or backed away)
             | full_mixed (full screens for the new steps, sheets for folder and notifications) | full_all
  commit     on_show (today's KeyVault.setup writes the header when the key is shown) | after_check
  copy       none | plain (Copy button) | sensitive (Copy marked ClipDescription.EXTRA_IS_SENSITIVE)
  secure     off | on (FLAG_SECURE on the passphrase and key steps)
"""
import itertools
import json
import math
import os

# ---- data -----------------------------------------------------------------------------------------------------------
# MEASURED 2026-12-11: Bouncy Castle 1.87 Argon2id (Kdf.derive's call shape) via app_process, median of 5 runs, in ms.
# design/kdf-bench-2026-12-11/ (Bench.java and the raw output per phone). The slower phone (OnePlus 6T, Android 11) sets the wait.
KDF_MS = {  # (MiB, passes): (OnePlus 9 Pro, OnePlus 6T)
    (32, 3): (200, 360),
    (64, 3): (405, 738),
    (128, 3): (859, 1700),
}
# STUDY: Shay et al., "Designing Password Policies for Strength and Usability", ACM TISSEC 2016, Table I
# (basic12/16/20 = at least 12/16/20 characters, nothing else) and Table II (median length).
SHAY = {  # min_len: (cracked % at 1e6, cracked % at 1e14, agree "remembering was difficult" %, median length)
    12: (9.1, 52.0, 27.4, 13),
    16: (7.9, 29.7, 30.1, 17),
    20: (5.6, 16.4, 32.9, 21),
}
# ASSUMED: the attacker budget is anchored at 1e14 guesses against today's setting (64 MiB x 3). Argon2id is
# memory-hard, so the guesses a fixed budget buys scale with 1 / (memory x passes). The study gives only the 1e6 and
# 1e14 points, so the cracked share between (or a little past) them is interpolated linearly in log10(guesses).
ANCHOR_GUESSES, ANCHOR_COST = 1e14, 64 * 3
# ASSUMED: four characters fit in short-term memory, so typing back the last group proves nothing about a saved copy;
# a one-character slip in a saved 32-character key falls in the last group with probability 4/32.
KEY_CHARS, GROUP = 32, 4
# ASSUMED (exposure weights, shape after Lunar's widget exposure table, harvested as sm.exposure_table): an open
# screenshot path (gallery, then photo backup, plus the Recents thumbnail) counts 1; a plain copy counts 1; a copy
# marked sensitive counts 0.5 (Android 13+ hides the clipboard preview, but the focused app and keyboard can still read it).
EXPOSE_SHOT = {"off": 1.0, "on": 0.0}
EXPOSE_COPY = {"none": 0.0, "plain": 1.0, "sensitive": 0.5}
# PORTED counting rules, from another of the owner's projects' tap counter (agreed with the owner): a tap is one
# touch on a control, a keystroke one key; each option takes its shortest sure path; the final button counts 1.
# ASSUMED paths: saving to a file is 2 taps (Save as file, then the picker's Save); fetching the key back from a
# password manager after the app cleared the clipboard is 7 taps (switch app, open the entry twice, copy, back,
# long-press, Paste).
FILE_SAVE_TAPS, FETCH_FROM_MANAGER_TAPS = 2, 7
# PORTED from another of the owner's projects (lost_unasked): a gesture that closes a surface holding unsaved state counts.
SHEET_DISMISS_GESTURES = 3  # swipe down, tap the shade, system Back


# ---- axes -----------------------------------------------------------------------------------------------------------
def cracked_pct(o):
    """1. Offline guess resistance: % of passwords chosen under this minimum that a fixed attacker budget cracks."""
    c6, c14, _, _ = SHAY[o["min_len"]]
    mib, passes = o["kdf"]
    guesses = ANCHOR_GUESSES * ANCHOR_COST / (mib * passes)
    x = (math.log10(guesses) - 6) / 8
    return round(c6 + (c14 - c6) * x, 1)


def assurance(o):
    """2. Recovery-key assurance: chance the check fails when the saved copy is broken, mean of two failure modes
    (no copy kept; one wrong character in the copy). Full entry assumes the app clears the clipboard first."""
    no_copy, typo = {"none": (0, 0), "checkbox": (0, 0), "last4": (0, GROUP / KEY_CHARS), "full": (1, 1)}[o["check"]]
    return round((no_copy + typo) / 2, 3)


def loss_paths(o):
    """3. Loss risk: single actions that leave a written vault whose recovery key was never saved."""
    n = 1 if o["check"] != "full" else 0  # Continue (or tick, or 4 remembered characters) without saving it
    if o["commit"] == "on_show":
        n += SHEET_DISMISS_GESTURES if o["container"] == "sheet" else 0
        n += 1  # leaving to paste it into a password manager, and the system ends the app: the key is gone
    return n


def exposure(o):
    """4. Exposure risk: open paths by which the secret leaves the app without the user meaning it to."""
    return EXPOSE_SHOT[o["secure"]] + EXPOSE_COPY[o["copy"]]


def effort(o):
    """5. Setup effort: taps + keystrokes for the passphrase, saving the key and the check (shortest sure path)."""
    median = SHAY[o["min_len"]][3]
    n = 2 * median + 1                                         # passphrase twice, Continue
    n += (1 if o["copy"] != "none" else FILE_SAVE_TAPS) + 1    # save the key, Continue
    n += {"none": 0, "checkbox": 1, "last4": GROUP + 1}.get(o["check"], 0)
    if o["check"] == "full":
        n += (FETCH_FROM_MANAGER_TAPS if o["copy"] != "none" else KEY_CHARS) + 1
    return n


def memo_difficult(o):
    """6. Memorability: % who agreed remembering the password was difficult (lower is better)."""
    return SHAY[o["min_len"]][2]


def consistency(o):
    """7. Consistency: container changes along folder -> passphrase -> key -> check -> notifications, plus one for a
    sheet that looks like the folder sheet but, unlike it, cannot be swiped away (same look, other behaviour)."""
    return {"sheet": 0, "sheet_locked": 1, "full_mixed": 2, "full_all": 0}[o["container"]]


def unlock_wait(o):
    """8. Unlock wait: seconds to derive the key on the slower test phone (MEASURED)."""
    return KDF_MS[o["kdf"]][1] / 1000


AXES = [("cracked_pct", cracked_pct, "min"), ("assurance", assurance, "max"), ("loss_paths", loss_paths, "min"),
        ("exposure", exposure, "min"), ("effort", effort, "min"), ("memo_difficult", memo_difficult, "min"),
        ("consistency", consistency, "min"), ("unlock_wait_s", unlock_wait, "min")]

SPACE = {
    "min_len": [12, 16, 20],
    "kdf": [(32, 3), (64, 3), (128, 3)],
    "check": ["none", "checkbox", "last4", "full"],
    "container": ["sheet", "sheet_locked", "full_mixed", "full_all"],
    "commit": ["on_show", "after_check"],
    "copy": ["none", "plain", "sensitive"],
    "secure": ["off", "on"],
}


def score(o):
    return {name: f(o) for name, f, _ in AXES}


def better_or_equal(a, b):
    return all((a[n] <= b[n]) if d == "min" else (a[n] >= b[n]) for n, _, d in AXES)


def dominates(a, b):
    return better_or_equal(a, b) and a != b


def main():
    keys = list(SPACE)
    rows = []
    for combo in itertools.product(*(SPACE[k] for k in keys)):
        o = dict(zip(keys, combo))
        rows.append({"option": o, "scores": score(o)})
    front = [r for r in rows if not any(dominates(s["scores"], r["scores"]) for s in rows)]
    # which values of each dimension survive anywhere on the front
    survive = {k: sorted({str(r["option"][k]) for r in front}) for k in keys}
    gone = {k: [str(v) for v in SPACE[k] if str(v) not in survive[k]] for k in keys}
    out = {"generated": "2026-12-11", "options": len(rows), "front": len(front), "survive": survive,
           "never_on_front": gone, "front_rows": front}
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    path = os.path.join(root, "design", "setup-flow-scores-2026-12-11.json")
    with open(path, "w", encoding="utf-8", newline="") as h:
        json.dump(out, h, indent=1, default=list)
    print(f"{len(rows)} options, {len(front)} on the front")
    for k in keys:
        print(f"  {k:10} on front: {survive[k]}   never: {gone[k]}")


if __name__ == "__main__":
    main()
