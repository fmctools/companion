# iOS TestFlight releases

The **iOS TestFlight** GitHub Actions workflow builds the companion on macOS,
runs WireKit and iOS app tests, then calls `make ios-testflight`. The Make target
archives and uploads the app, and `tools/testflight-public.ts` waits for Apple
processing, adds the build to the external tester group and requests Beta App
Review. Availability to testers still depends on Apple processing and approval.

## Triggers

- In **Actions → iOS TestFlight → Run workflow**, select the release branch or tag.
- Push an iOS release tag, for example `ios-1.0.1`, at the intended commit.

Ordinary branch pushes and pull requests do not upload a build. Android tags
(`android-*`) do not trigger this workflow. Uploads run one at a time; starting
another run does not cancel an active upload.

The workflow uses Xcode 26.3 and the iOS 26.2 iPhone 17 Pro simulator on
`macos-15`. Update the runner/Xcode/simulator combination together when the
runner image or Apple's upload requirements change. The generated Xcode project
is committed, so the release job does not need XcodeGen.

## Repository secrets

Add these in **Settings → Secrets and variables → Actions → Secrets**:

| Name | Value |
| --- | --- |
| `IOS_TEAM_ID` | Apple Developer team ID for the existing companion app. |
| `IOS_DISTRIBUTION_P12_BASE64` | Base64-encoded `.p12` containing two identities, each **with its private key**: the team's Apple Distribution certificate and an Apple Development certificate for CI. |
| `IOS_DISTRIBUTION_P12_PASSWORD` | Password used when exporting that `.p12`. Export it with a nonempty password. |
| `ASC_KEY_ID` | App Store Connect API key ID. |
| `ASC_ISSUER` | Issuer ID for the App Store Connect team API key. |
| `ASC_PRIVATE_KEY` | Complete contents of its `AuthKey_….p8` file, including the PEM header, footer and newlines. This value is not base64-encoded. |

On the Mac holding the distribution signing identity, export the certificate
with its private key from Keychain Access as a password-protected `.p12`, then
copy its base64 representation for the secret:

```sh
base64 -i distribution.p12 | pbcopy
```

Use the Apple team and App Store Connect app already associated with
`tools.fmc.companion`. The API key needs permission to upload builds, manage the
external beta group and submit Beta App Review. The existing automatic signing
also needs access to the team's Certificates, Identifiers & Profiles resources.
The account holder/admin should choose the appropriate key role and access.
The app identifier must have WeatherKit enabled, matching the app's entitlements.

The workflow imports the distribution identity into a temporary keychain.
`xcodebuild -allowProvisioningUpdates` uses the API key to obtain or update the
provisioning profile, as in the existing local release target. No separate
provisioning-profile secret or Apple ID password is used. An upload API key alone
is insufficient: it does not replace the distribution signing identity.

The archive step signs for development, so the `.p12` also carries an Apple
Development identity. Without one, Xcode creates a new development certificate
through the API on every run and soon hits the team's certificate limit. To
combine both identities, import each `.p12` into a scratch keychain and run
`security export -k <keychain> -t identities -f pkcs12 -P <password> -o ci.p12`.

## External tester group

An external TestFlight group must already exist for the app. If there is more
than one, add the repository **variable** `ASC_GROUP` with its exact name under
**Settings → Secrets and variables → Actions → Variables**. With one external
group, the existing script selects it automatically.

This workflow does not create a new app, tester group or public invitation link.
Those remain part of the initial App Store Connect setup.

## Build numbers and local releases

The existing Make target generates the build number from the current time
(`yymmdd.HHMM`). CI uses UTC. Use the same timezone for local releases to keep
numbering consistent:

```sh
TZ=UTC make ios-testflight
```

Check the newest TestFlight build before switching an existing release process
to UTC; the next number must be newer. The workflow does not change the app's
marketing version or infer it from a tag. Change `MARKETING_VERSION` in
`ios/project.yml` and regenerate the committed project when releasing a new app
version. The tag identifies the source commit to build.

## Results and credentials

Simulator test results are retained as the `ios-test-results-…` Actions artifact
for seven days. Signing files stay in the runner's temporary directory and are
removed by the final cleanup step, including on failure. They are not uploaded
as artifacts. No signing material belongs in the repository.

A processing timeout can occur after Apple has already accepted the archive.
Check App Store Connect before uploading another build. The existing publishing
script can finish distributing an already uploaded build without rebuilding:

```sh
bun tools/testflight-public.ts <build-number>
```

It reads `ASC_KEY_ID`, `ASC_ISSUER`, `ASC_KEY_PATH` and optional `ASC_GROUP` from
the environment. Do not put their private values in shell history or workflow
inputs.
