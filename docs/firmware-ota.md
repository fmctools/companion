# Firmware update (stock OTA)

The Firmware page installs a firmware the user picks over the stock OTA: WireKit `Ota.swift`, Android
`wire/Ota.kt`, ports of fmc_frontend `ota-image.ts` and `ble.ts` `flashFirmware`. `tools/ota-vectors.ts` records the
site's verdicts and written bytes into `ota-vectors.json`, which both test suites replay.

The page lists the records of the connected watch's own model (`device = 'watch_pro_2'` or `'watch_3_pro'`, from
its advertised name, WireKit `watchDevice`), and `checkOtaTarget` holds the image's board to that watch's board. On a
Watch 3 Pro the App Loader stub adds its model to the StubVersion reply and takes DATA on `0x90A9` (stock 1.0.1.77
handles `0x90A2` as Do Not Disturb); a loader whose header byte `0x38` names the other model is refused before
anything is sent (cmf-watch-sdk `install.py`).

Only a Watch Pro 2 image must end in an AGPS trailer: its receiver asks for that record, and an image without it (the
emulator-only form) stalls it mid-transfer. The Watch 3 Pro stock 1.0.1.77 image ends at its data end (header u32 at
`0x14`), and a real Watch 3 Pro took such images (cmf-watch-sdk #28), so a Watch 3 Pro image with anything after its
data is refused (`agps` per board in ota-image.ts `BOARDS`, `boardAgps` / `BOARD_AGPS` in the ports).

## Which firmware

The page lists one release per line of the watch's model: `patched` (FMC), `custom` (Cinder, from cmf-watch-sdk) and
each `stock` version, newest version first. A line is `firmwareLine` (WireKit `Ota.swift`, Android `wire/Ota.kt`): the
kind and the name up to " (draft", so the draft "Cinder (draft 1c1951c)" is the newest record of "Cinder", and a
second custom firmware with its own name is a line of its own. A draft that names itself otherwise starts a new line.
Each stock record is its own line: they are versions to go back to. Records without an image offer nothing.

Over BLE the watch tells only its stub number: FMC and Cinder are both stock 1.0.0.73 with a stub, so the page can't
see which one runs. The line last installed from here is stored on the phone (`firmware-line`, one for all watches);
without one it is the patched line. Update and the Watch tab's badge come only from that line, so Cinder is never
an update for an FMC watch; every other line has Install. A move to custom firmware warns that it hides most stock apps;
a move to stock or a lower stub carries fmc.tools' rollbackRisk text. After a flash the app waits for exactly the sent
stub (none for stock), since a move from Cinder to FMC goes down.

### Nightly builds

fmc-release CI uploads each new build as a draft (`published = false`). fmc_pocketbase's list rule shows drafts only to
accounts whose `users.role` is `tester` or `moderator`; the app sends the account's token and marks what it gets as a
draft, and never filters or grants anything itself. The Nightly builds switch (Watch tab, under the account; the same
field as fmc.tools/nightly) is `PATCH users/records/<own id>` with `{"role": "tester"}` or `{"role": ""}`, which the
server takes from anyone but a moderator (fmc_pocketbase migration `1756300000_tester_optin.js`). Turning it on asks
first. After it the firmware check runs again, over one under way; every check reads the account first, since the role
can change on the site.

Switching it off changes only the list. A custom line's builds share a stub, so Update compares versions
(`olderVersion`): the release before the draft on the watch is no update.

The App Loader comes inside the firmware from stub 58 on (`ownLoaderStub`; Ember and Cinder on a Watch Pro 2 since stub
37): the watch puts it over an older one at boot. There the store's loader is an update only when its package version is
newer, and it is not offered at all next to a firmware update that brings its own. On older firmware another build of
the same version is an update too: the watch reports only its CRC, so after a draft loader the released one shows as one.

### Install from a file

Install from File, under Other Firmware, takes a `.bin` from the phone's files: a build of one's own, or a stock image to
go back to. It goes through the same `installFirmware` as a release from fmc.tools, minus the download.

Before the checklist opens, and so before anything is sent, `inspectOtaFile` (WireKit `Ota.swift`, Android
`wire/Ota.kt`) runs `inspectOtaImage` over the whole file (magic, CRCs, bounds, `ota.xml`, the AGPS trailer) and holds
its board to the watch last read. A file over `otaMaxBytes` (128 MB) isn't read at all. `checkOtaTarget` checks the
board again against the watch the update connects to. The image has no signature: an intact image that doesn't work
passes all of it, which is what the checklist's warning is for. The checklist shows the file's name, its build string
and `version_code` (figOS-based builds keep stock's build string, so only the code tells them apart) and its board.

No version is refused, the same and older ones included: the watch compares files, not versions. Below 20 % of
charge (`otaMinBattery`) it refuses with `0C`, before anything is written; the app can't read the charge itself.

The image doesn't say its stub, so the wait after it can't be for one. `cameBack` takes any answer once a read has
failed since the firmware was sent, or an answer from another stub than before; the page then says the watch is back,
not what it runs. A firmware that doesn't answer the shell's key read ends in No answer.

Its line is `file:<name>`, which no fmc.tools record is on: no release shows as installed or as an update, they are all
under Other Firmware, and the page names the file last installed. Installing a release puts the page back on its line.

Run on the real images, read only: a figOS-based Watch Pro 2 build, stock 1.0.0.73 and the Watch 3 Pro's stock 1.0.1.77
pass for their own watch, and the last is refused for a Watch Pro 2
(`OTA_IMAGE=… OTA_WATCH="CMF Watch 3 Pro-0000" swift test --package-path ios/WireKit --filter realImage`). Nothing has been
flashed from a file onto a real watch yet.

### Release notes

Release notes come from `firmwares.changelog` (fmc_pocketbase migration `1755300000_firmware_changelog.js`):
`[{version, stub?, notes}]`, newest first. The update's card shows their first lines and More; an Other Firmware row
opens them on a tap. For the installed line the
entries newer than the watch's stub when an update is on offer, else the installed stub's entry (the newest one on a
stock watch); for the App Loader the newest entry, since the watch reports only its CRC.

## The page

`FirmwareModel.update` (iOS `Update`, Android `FirmwareModel.Update`) is the update from Install to the watch
answering with it: downloading (with the bytes, once the server sends the size), connecting, sending (the watch's own
percent and the time left), restarting (the model reads the watch every 20 s for 10 min), then done, no answer or
failed at one of those steps. The model runs the wait itself, so the update goes on off the page; the Watch tab's
Firmware row shows where it is. Install opens a checklist (close Nothing X, charge, phone next to the watch) in place
of an alert, with the line-switch warnings above it; a failed connect opens it again on Try Again. The installed
line's update is a card of its own; the other lines are rows under Other Firmware, folded until its header is tapped
(below the watch's own section), each with Install. The back button
and the tab bar are gone while the phone does the work.

iOS DEBUG builds open the page in any state without a watch: `-firmware <state>`, one of
`FirmwareModel.demoStates` (`stock`, `update`, `switch`, `progress`, `done`, `failed`, `file`, `fileinstalled`, …). Screenshots of each:
`xcrun simctl launch <sim> tools.fmc.companion -firmware progress`, then `xcrun simctl io <sim> screenshot`.
Android DEBUG builds have the file's states: `adb shell am start -n tools.fmc.companion.dev/tools.fmc.companion.MainActivity
--es demo firmware-file` (`firmware-fileinstalled`, `firmware-filedone`, or `firmware-stock` to pick a real file).

## Emulator run (2026-11-18)

The Android app, unmodified apart from two lines that show the Firmware page and its Install button without a
connected Watch tab, flashed the published image (`1.0.0.73-wp2.8`, stub 5, 57 MB) into the virtual watch of
cmf-watch-sdk:

- the watch pulled 943 ranges (header, ota.xml, the AGPS trailer, TEMP.bin), the app's percent matched the
  watch's own, then `d2h_end 1` (image valid), commit, `ota success` and the OTA reboot;
- `emu recover` installed the staged update; the resulting NOR answers `wp2apps list` with stub 5, the original
  `paired-nor.bin` has no stub.

A first run broke at the watch's 30% because the Android emulator hung and dropped the link: the watch dropped the
update (`ota state 1->3`, then `OTA_INIT`) and installed nothing.

How:

1. `emulator -avd <avd> -no-window -no-snapshot-load -netsim-args '--hci-port 17310'`: the emulator starts
   `netsimd` with that H4 port. With a window it hung after ~10 minutes, twice.
2. Install the app with the two lines changed: `FirmwareScreen`'s `offer = true`, and the Watch tab's Firmware row
   shown without `Phase.Checked`. The Watch tab can't read the virtual watch: it takes only a connected or bonded
   watch, and the virtual one doesn't bond (Settings › Pair new device stays at "Pairing…"). The OTA scans for it.
3. In cmf-watch-utils: `emu run … --nor <cmf-watch-sdk>/runs/e2e/paired-nor.bin --headless --allow-reboot
   --ota-snapshot --hci-port 17310 --qmp-port 17320 --output <out>/stage`, then `emu recover` as in
   cmf-watch-sdk `scripts/emu-ota`.
4. Keep the virtual screen on, or stock suspends into S3BT (which this QEMU doesn't model) after 15 s:
   `while sleep 5; do printf 't 1 233 233\nt 0 233 233\n' >> <out>/stage/input.txt; done`. Stop it while a
   host binds (`wp2apps list`), or the taps confirm the bind popup.
5. Firmware › Install › Install. About 10 minutes over Netsim.
