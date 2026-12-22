# card-vectors.json: the card list left of the watch face (stock 0x906D) in both models' encoding, made by the SDK's
# own wp2apps.cards. Both apps' tests read it (WireKit CardFormat, Android wire CardFormat).
#   $CMF_SDK/.venv/bin/python tools/card-vectors.py > ios/WireKit/Tests/WireKitTests/card-vectors.json
# CMF_SDK: a cmf-watch-sdk checkout with the Watch 3 Pro's cards (default ~/Developer/pet/cmf-watch-sdk); run it
# with the SDK's venv.
import json, os, sys

sys.path.insert(0, os.path.join(os.path.expanduser(os.environ.get("CMF_SDK", "~/Developer/pet/cmf-watch-sdk")), "src"))
from wp2apps.cards import WP2, WP3, Cards, Mapped, View, Widgets, decode, encode_set, to_json  # noqa: E402

ok = {
    "watch_pro_2": (WP2, [
        Cards(False, ()),
        Cards(True, (View(0xB2), Widgets(((0x19, 0), (WP2.app_widget, 2))))),
        Cards(False, (Widgets(((1, 0), (25, 3), (37, 0), (49, 255))), View(0xF8))),
        Cards(False, (View(0x5A),) * 8)]),
    "watch_3_pro": (WP3, [
        Cards(False, (Mapped(0x21), Mapped(0x19), Widgets(((0x0C, 0), (WP3.app_widget, 0x105))), View(0x151))),
        Cards(True, (Widgets(((0, 0), (1, 1), (2, 2), (3, 0xFFFF))),))]),
}
bad = {
    "watch_pro_2": ["01", "010001", "01000102b2", "01000101030700", "01000107", "010001031900"],
    "watch_3_pro": ["010001010119", "0100010119", "0100010321", "01000104"],
}
for device, replies in bad.items():
    for r in replies:
        try:
            decode(bytes.fromhex(r), ok[device][0])
        except ValueError:
            continue
        raise SystemExit(f"decode took {device} {r}")
print(json.dumps({
    "ok": [{"device": d, "list": to_json(c), "hex": encode_set(c, wire).hex()} for d, (wire, cs) in ok.items() for c in cs],
    "bad": [{"device": d, "hex": r} for d, rs in bad.items() for r in rs],
}, indent=1))
