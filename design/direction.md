# Amicorum design direction

Read first by every design skill. Holds the owner's rulings, the purpose profile and the pass count.

## Owner rulings

- 2026-12-11: the fingerprint is optional and never needed for normal function.
- 2026-12-11: notifications show names only when the phone is unlocked; widgets show nothing while
  the optional app lock is on and the app is locked; a recovery key is offered at setup.
- 2026-12-13: on a phone whose own lock-screen setting shows sensitive content, Android shows the
  names anyway and an app cannot override it. Kept as is, with a "Names on lock screen" row in
  Settings that says how the phone stands and opens its setting (SPEC R46).

## Purpose profile (written by Claude from the brief, 2026-12-11; not yet confirmed by the owner)

| Field | Value |
|---|---|
| purpose | gather and keep knowledge of, and relationships with, the people in one's life |
| posture and hands | phone, portrait, one thumb for looking up, two for writing |
| context | indoors or on the move; looking someone up takes seconds, writing notes takes minutes |
| frequency | look up a person: several times a week; add a note or contact: weekly; setup: once |
| stakes | lost notes; private notes about other people disclosed |
| data | highly sensitive |
| register | tone 0.15, referent none: no scores, streaks or "behind" framing |
| requirements that lead | to be chosen with the owner before the layout exploration (roadmap phase L) |

## Passes

- 2026-12-11: setup and unlock flow, `docs/setup-flow-2026-12-11.md`.
