// Regenerates ios/WireKit/Tests/WireKitTests/face-compat-vectors.json from the site's own assertWatchCompat
// (editor/core/format/compat.ts) and its test faces (tests/proc-face.ts), so both apps refuse the widgets and formats
// fmc.tools refuses, on the same watch and stub.
//   FMC_FRONTEND=~/Developer/pet/fcm-group/fmc_frontend bun tools/face-compat-vectors.ts > ios/WireKit/Tests/WireKitTests/face-compat-vectors.json
const root = process.env.FMC_FRONTEND ?? `${process.env.HOME}/Developer/pet/fcm-group/fmc_frontend`;
const { assertWatchCompat, procWidgets, PRO2_FACES_STUB, PRO2_TESTED_BYTES, unpackedBytes } =
  await import(`${root}/src/lib/modules/editor/core/format/compat.ts`);
const { buildBin, parseBin, TAG } = await import(`${root}/src/lib/modules/editor/core/format/index.ts`);
const { faceBin, imageNode, procNode, squares } = await import(`${root}/tests/proc-face.ts`);

const toHex = (d: Uint8Array) => Buffer.from(d).toString("hex");
const face = (p: any) => faceBin([procNode(p)], p.images ? squares(p.images.length) : []);
const group = (child: object) => ({ tag: TAG.group, subs: [{ tag: TAG.frame, hex: "00000000d201d20100" }, child] });
const big = (n: number, cf: number) => squares(n, cf).map((r: any) => ({ ...r, w: 464, h: 464 }));
const unreadable = face({ type: 6 }).slice();
unreadable[36 + 3 + 3 + 1] = 0xff;
unreadable[36 + 3 + 3 + 2] = 0xff;
const thumbA8 = parseBin(faceBin([imageNode([0])], squares(1)));
thumbA8.resources[thumbA8.resources.length - 1] = squares(1, 14, 8, 8)[0];

const faces: [string, Uint8Array][] = [
  ...[0, 1, 2, 3, 4, 5, 6, 7].map((t): [string, Uint8Array] => [`type${t}_images`, face({ type: t, images: [0] })]),
  ...[4, 5, 6, 7].map((t): [string, Uint8Array] => [`type${t}`, face({ type: t })]),
  ["type4_short_struct", face({ type: 4, tail: "", conditions: "010b02630000" })],
  ...[8, 12, 0xff, 0x100, 0xffff].map((t): [string, Uint8Array] => [`type${t}`, face({ type: t })]),
  ...[2, 3, 6, 9, 24, 25, 27].map((len): [string, Uint8Array] => [`type8_payload${len}`, face({ type: 8, len })]),
  ["nested_groups", faceBin([group(group(procNode({ type: 6, images: [0] })))], squares(1))],
  ["no_widget", faceBin([imageNode([0])], squares(1))],
  ["unreadable", unreadable],
  ["etc2_3", faceBin([0, 1, 2].map((i) => imageNode([i])), big(3, 28))],
  ["etc2_4", faceBin([0, 1, 2, 3].map((i) => imageNode([i])), big(4, 28))],
  ["etc2_run", faceBin([0, 2, 4, 6].map((i) => imageNode([i, i + 1])),
    big(4, 28).flatMap((r: any, i: number) => [r, squares(4, 5).map((r: any) => ({ ...r, w: 280, h: 280 }))[i]]))],
  ["a8", faceBin([imageNode([0])], squares(1, 14))],
  ["a8_heavy", faceBin([0, 1, 2, 3].map((i) => imageNode([i])), big(4, 14))],
  ["a8_frame", faceBin([imageNode([0, 1])], [...squares(1, 5, 8, 8), ...squares(1, 14)])],
  ["a8_thumbnail", buildBin(thumbA8)],
  ["a8_and_type6", faceBin([procNode({ type: 6, images: [0] })], squares(1, 14))],
];

// what the gate says, by kind: the apps word their own messages
async function check(bin: Uint8Array, device: string | null, stub: number | null) {
  let asked = 0;
  try {
    await assertWatchCompat(bin, device, async () => (asked++, stub));
    return { refuse: null, asked: asked > 0 };
  } catch (e: any) {
    const m = String(e.message);
    const type = Number(m.match(/type (\d+)/)?.[1] ?? NaN);
    const bytes = () => Math.max(...parseBin(bin).screens.map((s: any) => unpackedBytes(s, parseBin(bin).resources)));
    const refuse = /can't read this file/.test(m) ? { kind: "unreadable" }
      : /no supported watch/.test(m) ? { kind: "unknownWidget", type }
      : /Watch 3 Pro widget/.test(m) ? { kind: "pro3Widget", type }
      : /A8 images/.test(m) ? { kind: "a8", bytes: bytes(), heavy: bytes() > PRO2_TESTED_BYTES }
      : /ETC2 images need/.test(m) ? { kind: "etc2Heavy", bytes: bytes() }
      : { kind: m };
    return { refuse, asked: asked > 0 };
  }
}

const runs: [string | null, number | null][] = [
  ["watch_pro_2", null], ["watch_pro_2", 11], ["watch_pro_2", 12], ["watch_pro_2", 13],
  ["watch_3_pro", null], [null, null], [null, 12],
];
const widgets = (bin: Uint8Array) => {
  try {
    return procWidgets(bin);
  } catch {
    return null;
  }
};

console.log(JSON.stringify({
  minStub: PRO2_FACES_STUB, testedBytes: PRO2_TESTED_BYTES,
  faces: await Promise.all(faces.map(async ([name, bin]) => ({
    name, hex: toHex(bin), widgets: widgets(bin),
    checks: await Promise.all(runs.map(async ([device, stub]) => ({ device, stub, ...(await check(bin, device, stub)) }))),
  }))),
}, null, 1));
