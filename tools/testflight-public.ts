// Submits an uploaded build for Beta App Review and puts it into TestFlight's external (public) group.
// bun tools/testflight-public.ts <build number>   (`make ios-testflight` runs it after the upload)
// env: ASC_KEY_ID, ASC_ISSUER, ASC_KEY_PATH; ASC_GROUP picks the group by name when there are several external ones.
import { readFileSync } from "fs";

const BUNDLE = "tools.fmc.companion";
const build = process.argv[2];
const { ASC_KEY_ID: kid, ASC_ISSUER: iss, ASC_KEY_PATH: keyPath, ASC_GROUP: groupName } = process.env;
if (!build || !kid || !iss || !keyPath) throw new Error("usage: ASC_KEY_ID=… ASC_ISSUER=… ASC_KEY_PATH=… bun tools/testflight-public.ts <build>");

const b64url = (b: ArrayBuffer | Uint8Array | string) =>
  Buffer.from(typeof b === "string" ? b : new Uint8Array(b)).toString("base64url");
const pem = readFileSync(keyPath, "utf8").replace(/-----[^-]+-----|\s/g, "");
const key = await crypto.subtle.importKey("pkcs8", Buffer.from(pem, "base64"), { name: "ECDSA", namedCurve: "P-256" }, false, ["sign"]);

// ponytail: a fresh 20-minute token per request, cheap next to the network
async function token() {
  const now = Math.floor(Date.now() / 1000);
  const body = `${b64url(JSON.stringify({ alg: "ES256", kid, typ: "JWT" }))}.${b64url(JSON.stringify({ iss, iat: now, exp: now + 1200, aud: "appstoreconnect-v1" }))}`;
  return `${body}.${b64url(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, key, new TextEncoder().encode(body)))}`;
}

async function asc(path: string, init: { method?: string; body?: unknown } = {}): Promise<any> {
  const r = await fetch(`https://api.appstoreconnect.apple.com/v1/${path}`, {
    method: init.method ?? "GET",
    headers: { Authorization: `Bearer ${await token()}`, "Content-Type": "application/json" },
    body: init.body && JSON.stringify(init.body),
  });
  const text = await r.text();
  if (!r.ok) throw Object.assign(new Error(`${init.method ?? "GET"} ${path}: ${r.status} ${text}`), { status: r.status });
  return text ? JSON.parse(text) : null;
}

const app = (await asc(`apps?filter[bundleId]=${BUNDLE}`)).data[0];
if (!app) throw new Error(`no app ${BUNDLE} in App Store Connect`);

const groups = (await asc(`apps/${app.id}/betaGroups?limit=200`)).data.filter((g: any) => !g.attributes.isInternalGroup);
const group = groupName ? groups.find((g: any) => g.attributes.name === groupName) : groups[0];
if (!group || (!groupName && groups.length > 1))
  throw new Error(`pick an external group with ASC_GROUP: ${groups.map((g: any) => g.attributes.name).join(", ") || "none, create one in TestFlight"}`);

// the upload usually shows up within 15 min, but took 33 on 2026-12-29 (build 261229.1401): wait up to 90
let b: any;
for (let i = 0; ; i++) {
  b = (await asc(`builds?filter[app]=${app.id}&filter[version]=${build}&limit=1`)).data[0];
  const state = b?.attributes.processingState;
  if (state === "VALID") break;
  if (state === "FAILED" || state === "INVALID") throw new Error(`build ${build} is ${state}`);
  if (i >= 180) throw new Error(`build ${build} not processed after 90 min (${state ?? "not listed"}); run again later`);
  console.log(`build ${build}: ${state ?? "not listed yet"}, waiting`);
  await Bun.sleep(30_000);
}

try {
  await asc("betaAppReviewSubmissions", { method: "POST", body: { data: { type: "betaAppReviewSubmissions", relationships: { build: { data: { type: "builds", id: b.id } } } } } });
  console.log("submitted for Beta App Review; testers get it once approved");
} catch (e: any) {
  if (e.status !== 409 && e.status !== 422) throw e;
  console.log(`not submitted: ${e.message}`); // already submitted, or approval not needed for this build
}
// Adding to the external group answers 404 ("no resource of type 'builds'") until Beta App Review approves the build
// (2026-12-17: 404 for 20 min from the build side and the group side alike, then accepted once the review state was
// APPROVED). So wait for the approval, then add. A first build of a new version can wait days for review: then this
// gives up after 45 min, and the build goes into the group by hand (TestFlight > the group > Builds > +).
for (let i = 0; ; i++) {
  const review = await asc(`builds/${b.id}/betaAppReviewSubmission`).then((r: any) => r.data?.attributes?.betaReviewState);
  if (review === "APPROVED") break;
  if (review === "REJECTED") throw new Error(`build ${build}: Beta App Review rejected it`);
  if (i >= 90) throw new Error(`build ${build}: Beta App Review still ${review} after 45 min; add it to "${group.attributes.name}" once approved`);
  console.log(`build ${build}: Beta App Review ${review}, waiting`);
  await Bun.sleep(30_000);
}
// the group-side betaGroups/{id}/relationships/builds answered 404 for a VALID build (2026-12-11); the build side works.
// It too answers 404 for a while after the approval: 5 min weren't enough on 2026-12-18 (build 261218.1509), the add
// went through about an hour later. So retry for up to an hour.
for (let i = 0; ; i++) {
  try {
    await asc(`builds/${b.id}/relationships/betaGroups`, { method: "POST", body: { data: [{ type: "betaGroups", id: group.id }] } });
    break;
  } catch (e: any) {
    if (e.status !== 404) throw e;
    if (i >= 120) throw new Error(`build ${build}: still 404 adding it to "${group.attributes.name}" an hour after the approval; add it by hand or run this again`);
    if (i % 10 === 0) console.log(`build ${build}: approved, the group doesn't take it yet (404), waiting`);
    await Bun.sleep(30_000);
  }
}
console.log(`build ${build} added to "${group.attributes.name}"`);
