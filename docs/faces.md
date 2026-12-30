# The faces on the watch

How the app knows which faces the watch has and whether one more fits. Read off the stock firmware (Ghidra, Watch Pro 2
1.0.0.73 and Watch 3 Pro 1.0.1.77) on 2026-12-24 and checked against `a055` payloads logged from real watches
(`dial-list-vectors.json`). The code: `DialList`, `StockSession`, `installFace` in `Stock.swift` / `Stock.kt`.

## The list

`0xFFFF9055` with `00` asks for it, `0xFFFFA055` brings it: `01 ‖ active ‖ count ‖ table size ‖ count × u32 LE id`.

- Every face is listed, side-loaded ones too. `FFFFFFFF` is the photo ("Album") face, an entry like any other, not a
  separator; a Watch 3 Pro also has `FFFFFFFE` and `FFFFFFFD`.
- `table size` is a constant, 7 or 14. It is not how many faces fit.
- At most 10 entries are sent on both models. A Watch 3 Pro holds more, so 10 entries mean "10 or more".
- `count` 0 (`01 00 00 07`) comes right after a boot, before the list is loaded: ask again.
- The watch sends it neither after an upload nor after a set: ask.

The app keeps no list of its own. Ids it remembers are only for names and previews: a face deleted on the watch or in
Nothing X would stay in such a list and take a place that is free.

## How many faces fit

| | Watch Pro 2 (`0x100DE10C`) | Watch 3 Pro (`0x100D6E98`) |
|---|---|---|
| ordinary faces | 6 | 11 |
| table, special faces included | 7 | 14 |

There is one special face on a Watch Pro 2 and three on a Watch 3 Pro, so the ordinary count alone decides. A factory
Watch Pro 2 has 6 faces: it is full, though its header says 6 and 7.

## Upload answers

The list changes only after the whole file is in. Whatever goes wrong, the finish (`A065`) says `0A`: no room, an id the
watch has, the id to replace not there, a file it can't read, a transfer that failed. So after an `0A` the app reads the
list again, and asks for a face to replace only if the list is full. `init2` (`A075`) does not look at the room at all.

- `new` already on the watch is refused, `old == new` included. To install a face again: take it off, then append.
- `new = 0` deletes `old`; the file is pulled but not read.
- The watch keeps its last face.

## Set

`9055` with `01 ‖ active ‖ count ‖ 00 ‖ ids` keeps the sent ids and drops the rest, so a list that may be cut is never
sent back (`listCut`). Delete then goes through the upload (`new = 0`); switching the face is left to the watch.

Not tried on hardware: filling a Watch 3 Pro to 11, and the cut list.

## The key, and the other app on the link

Faces, widgets and the firmware go over the stock session, not over K. The watch has one authkey and one session key,
whoever is connected (cmf-watch-sdk `docs/recon.md`, "Bind popup, authkey and session key"):

- `0x804B` makes a new session key. The app that had the session before hears `A061` for its next frame; Gadgetbridge then
  says "Authentication failed" and disconnects, though its key is good. So the app opens a session only when it needs one.
- `0x8047` makes a new authkey, and the other app needs that one from then on. Android binds only after a yes
  (`Bind.ASK`, `KeyAskDialog`), which also takes the key Gadgetbridge has.
- The first `0x8049` may only open the pairing window and get no answer. That says nothing about the key: it is sent again
  after 1.2 s, and the `0x804D` at the end closes the window. Confirming the window zeroes the authkey.

Everyone on the link hears the nonce (`0x004C`), sealed with the authkey. With the same key the app gets the other
one's session key from it (`liveSession`, `WatchKeys`) and goes on in that session (`StockSession.resume`): nobody
disconnects. It has to be on the link when the nonce goes by, so in practice with Services for watch apps on. A firmware
update always opens a session of its own.

iOS still opens its own session each time and binds when the watch doesn't answer.
