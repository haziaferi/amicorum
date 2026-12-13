# Setup and unlock flow: checked against the skills, 2026-12-11

The owner asked whether the proposed flow (12-character minimum, type back the last group of the
recovery key) is the best option. Checked with `design-optimization:app-register-layout`
(screens, order, register, pinned controls, route cost) and, because no installed skill covers
passphrase or recovery-key rules, against NIST SP 800-63B-4 and Apple's recovery-key setup.

## MEASURED

```
first screen   nothing drawn yet for the new steps; the existing first-run card (forgetmenot's
               OnboardingSheet) is a modal bottom sheet: title, one paragraph, "Not now" + primary
               button [estimate, read from ui/screens/home/Onboarding.kt:132]
pane fill      not measured (Compose source, no render of the first-run card exists)
occlusion      not measured
checks         not run: ck layout needs HTML; these screens exist only as a spec
```

## Purpose profile (mine, from the brief; recorded in design/direction.md)

| Field | Value |
|---|---|
| purpose | keep a private record of the people in one's life; these steps protect it, once |
| posture and hands | phone, portrait, one or two thumbs, keyboard up |
| context | indoors, unhurried, a few minutes, once per vault or device |
| frequency | setup once per vault; unlock once per new phone or after a reset; passphrase change rare |
| stakes | no recovery key + forgotten passphrase = data lost for good; weak passphrase = a leaked copy of the folder can be read |
| data | highly sensitive: notes about other people |
| requirements that lead | nothing dismisses an unsaved recovery key; the field stays visible above the keyboard (V7); show/paste allowed; text controls say exactly what happens; the floors |
| requirements that do not apply | density targets and thumb-reach tuning (each step is done once); register_fit (below) |

## Register

App purpose: knowledge of and care for people, no scores or streaks. Tone 0.15, referent `none`
(no "behind", no comparison). Purpose-integrity check: passes (protecting the data serves the
owner, not engagement). **The setup and unlock steps are exempt**: one-off security steps with no
accountability or comparison over repeat visits. Their wording should still be calm, never alarming.

Out of the skill's scope, flagged as it asks: what notifications and widgets disclose on the lock
screen is a content-discretion question (the owner decided it on 2026-12-11).

## Screens

| Screen | Section order | Emphasis | Depth | Why |
|---|---|---|---|---|
| 1 Choose folder (existing) | what it is for · pick folder · Not now | pick folder | 1 | unchanged; skipping is fine here: no folder, nothing stored |
| 1b Another device? (added 2026-12-13, SPEC D-R44) | why it matters · "Yes, on another phone or tablet" · "No, this is the first" | the answer | 1 | exempt; only for an empty folder, which a second phone's unsynced folder also is |
| 1c Waiting for the other device | what is missing · "Nothing has arrived yet." · "Set up a new vault instead" · Check now | Check now | 1 | exempt; looks again every 3 s and becomes 2d when the vault arrives |
| 2a Create passphrase | what it protects (one line) · passphrase · repeat · guidance line · Suggest one · Continue | the passphrase field | 1 | exempt, no register |
| 2b Recovery key | the key · Copy / Save as file · why it matters · Continue · "Don't make one" (last, quiet) | the key | 1 | exempt |
| 2c Check the recovery key | enter or paste the key · Check · Back | the field | 1 | exempt: this is the skill's "verification step" |
| 2d This folder is locked | passphrase · Unlock · "Use the recovery key instead" | the field | 1 | exempt |
| 2e Folder states (forgetmenot data, header missing, unreadable, unavailable) | what was found · what it means · Try again / Pick another folder | the next action | 1 | exempt |
| 3 Notifications (existing) | unchanged | | | |

**Pinned controls:** the primary action sits in the same place, at the bottom above the keyboard,
on 2a–2e; Back sits top-left; secondary text actions sit under the primary, never beside it.

## Scored on the owner's eight axes (2026-12-11, later the same day)

`python -I tools/setup_flow_axes.py` scores 1,728 combinations of seven choices and keeps those no other beats on
every axis (no weights). 108 remain. The output is in `design/setup-flow-scores-2026-12-11.json`; the axes,
their sources and their assumptions are in the script's header.

**Settled: never on the front, whatever else is chosen**

| Choice | Loses to | Why |
|---|---|---|
| write the vault when the key is shown (today's `KeyVault.setup`) | write it after the check passes | a swiped sheet, or the system ending the app while the owner saves the key in a password manager, leaves a vault whose key is gone; after the check nothing is written until it works |
| screenshots allowed | `FLAG_SECURE` on | exposure 1 lower, nothing else changes |
| plain Copy | Copy marked sensitive | exposure 0.5 lower, same effort |
| "I saved it" checkbox | no check at all | proves nothing more, costs a tap |
| full screens for the new steps only | sheets throughout, or full screens throughout | two container changes in one flow; nothing gained once the vault is written after the check |
| a sheet that cannot be swiped away | an ordinary sheet | looks like the folder sheet but behaves differently; nothing gained once nothing is written before the check |

**Owner trade-offs: on the front in every value**

| Choice | Gains | Costs |
|---|---|---|
| minimum 12 / 16 / 20 | cracked share 52.0% / 29.7% / 16.4% at the anchor budget | "remembering was difficult" 27.4% / 30.1% / 32.9%; 8 more keystrokes per 4 characters (typed twice) |
| Argon2id 32 / 64 / 128 MiB × 3 | cracked share moves about 1.6 points per doubling | 0.36 / 0.74 / 1.70 s on the 6T (0.20 / 0.41 / 0.86 s on the 9 Pro), measured |
| recovery check none / last group / full | assurance 0 / 0.06 / 1; loss paths 1 / 1 / 0 | effort +0 / +5 / +8 (pasted from a password manager) or +33 (typed) |
| Copy (sensitive) or no Copy | no Copy: exposure 0.5 lower | full check typed instead of pasted: +25 |
| sheets or full screens throughout | tie on all eight axes | full screens throughout also redraw the folder and notification steps |

**Withdrawn from the first pass above:**
- "Full-screen steps, not the bottom sheet, for 2a–2c" (item 1 below). Scored, that layout never reaches the
  front. The real fix for a swiped-away key is to write the vault only after the check passes; with that, a sheet
  loses nothing.
- "Argon2id at 64 MiB takes a few seconds on a phone" (item 6). Measured: 0.41 s and 0.74 s.

**The 15-character minimum**, which NIST asks for, sits between two measured policies. The study's figures for 16
are the nearest data; 15 is somewhat weaker than 29.7%.

**What the axes do not see:** the room above the keyboard. In the mock-up
(`design/mockups/setup-flow-2026-12-11.png`, 393 × 851 dp with a 281 dp keyboard estimate), the passphrase sheet
fits the explanation, two fields, Suggest one and Continue, ending 297 dp from the bottom. A full screen would give
about 70 dp more (no drag handle, no top gap) [estimate]. Continue moves between the keyboard steps (297 dp from the
bottom) and the key step (16 dp) by construction, because it rides on the keyboard. A full-screen flow has the same
move.

## What changed from the proposal, and why (first pass, before scoring)

1. **Full-screen steps, not the bottom sheet, for 2a–2c.** A modal sheet can be swiped away. On 2b
   that would lose a recovery key that is never stored anywhere. Two fields and a keyboard also
   crowd a sheet. Steps 2a–2c have no "Not now": once a folder is picked it cannot be used without
   a vault. Not now stays on step 1.
2. **Passphrase: 15 characters minimum, not 12**, plus a check against a short list of common
   passwords, no rules about symbols, spaces allowed, paste and "show" allowed, and a guidance line.
   NIST asks for 15 when a password is the only factor (as quoted by the sources below; the
   numbered list did not come through when the NIST page was read). NIST's own appendix adds that
   a secret open to *offline* guessing needs to be "orders of magnitude" stronger than one behind
   a rate-limited login, and the vault header sits in a synced folder where a copy can be guessed
   offline. Argon2id slows each guess; it does not make a weak passphrase strong.
3. **A "Suggest one" button** that generates a passphrase of random words. Length from a few
   common words is the easiest strong secret to remember (NIST: "the use of passphrases ... is
   often an effective way to create a longer password").
4. **Confirm the recovery key by entering all of it, not the last group.** Typing back four
   characters proves the screen was seen, not that a working copy exists. Entering the whole key
   (pasting from where it was saved is fine) runs the real recovery check against the vault, so a
   copy with a typo is caught while it can still be fixed. Apple's recovery-key setup does the same
   ("confirm your recovery key by entering it"). The cost is 32 characters once; Step 2.6 weights a
   one-off step lightly.
5. **No screenshots on 2a–2c** (`FLAG_SECURE`). A screenshot lands in the gallery and usually in a
   photo backup. "Save as file" goes through the system file picker to a place the owner chooses.
6. **Unlocking shows progress.** Argon2id at 64 MiB takes a few seconds on a phone; the button
   shows that work is under way and a wrong passphrase gets a calm one-line message. No lockout:
   it would protect nothing, since the header can be copied and guessed elsewhere.
7. **Normalisation stays NFC**, which NIST 800-63B-4 names. No code change needed.

## Questions for the owner

- Language and source of the word list for "Suggest one" (English, Italian, both). The licence of
  the list has to fit GPL-3.0; not checked yet.
- Whether "Save as file" is enough, or a printable page is also wanted.

## Not checked

- The `dk register` search: it converged at the same score for every candidate on both screens it
  was run on (labels only, six sections), so it could not rank the options. Superseded by the axis scoring above.
- The study's participants mostly used desktop keyboards (1.5% on mobile) and were tested about two days later;
  Amicorum's passphrase may go unused for months. Memorability is likely worse for every option alike.
- No published GPU rate for Argon2id was found, so the attacker budget is an anchor (1e14 guesses at 64 MiB × 3),
  not a measured attacker. Ranking within each choice does not depend on it.
- "Suggest one" is not scored: no figures were found for how many people take a suggested passphrase, or how well
  they remember it.
- `ck layout` geometry: nothing is drawn yet.

## Sources

- NIST SP 800-63B-4, [Authenticators](https://pages.nist.gov/800-63-4/sp800-63b/authenticators/)
  and [Appendix A, Strength of Passwords](https://pages.nist.gov/800-63-4/sp800-63b/passwords/)
- Length tiers as quoted by [Enzoic](https://www.enzoic.com/blog/nist-sp-800-63b-rev4/) and
  [Netwrix](https://netwrix.com/en/resources/blog/nist-password-guidelines/)
- Apple, [Set up a recovery key for your Apple Account](https://support.apple.com/109345)
