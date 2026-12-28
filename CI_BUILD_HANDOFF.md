# Lumen Presets CI Build Handoff

## Repository and branch

- Repository: `arslandevpk/lumen-android`
- Target branch: `lumen-presets`
- Source application ID: `com.lumen.viz`

## Workflow locations

- GitHub Actions: `.github/workflows/lumen-presets-build.yml`
- CircleCI: `.circleci/config.yml`
- CircleCI orchestration script: `ci/lumen_presets_build.sh`
- CircleCI workflow: `lumen-presets-build`
- CircleCI jobs: `orchestrate-lumen-presets`
- Historical workflow: `lumen-session-diagnostics` remains unchanged and remains filtered to `copilot/lumen-session-diagnostics`.

## Trigger behavior

GitHub Actions runs only for tags matching `lumen-ci-build-*`. It does not run on branch pushes, pull requests, schedules, or `workflow_dispatch`. Ordinary pushes to `lumen-presets` do not start an APK build.

CircleCI pipeline parameter `build_lumen_presets` is boolean and defaults to `false`. `lumen_presets_expected_sha` is optional string and defaults to an empty string. The orchestration workflow only runs with the boolean explicitly true, a `lumen-presets` requested branch, and no tag pipeline.

## Required CircleCI variables

- `LUMEN_GITHUB_TOKEN`: dedicated GitHub credential permitted to read repository contents and Actions, create the temporary tag, read workflow runs/artifacts, and delete only the tag it created.
- `LUMEN_KEYSTORE_BASE64`: existing PKCS12 keystore, not stored in source or GitHub Actions.
- `LUMEN_KEYSTORE_PASSWORD`: existing keystore and key password.
- `LUMEN_KEY_ALIAS`: existing PKCS12 key alias.

GitHub Actions requires no signing secrets. It has `contents: read` permissions only.

## GitHub token permissions

- Repository metadata and contents read
- Actions read
- Contents write for temporary tag creation/deletion

The credential should be limited to `arslandevpk/lumen-android`.

## Remote toolchain

- Java 17
- Android platform 35
- Android build-tools 35.0.0
- NDK `27.2.12479018`
- CMake `3.22.1`
- Gradle `8.9`
- ABI `arm64-v8a`
- Effective build: `gradle --no-daemon --stacktrace -PlumenAbi=arm64-v8a :app:testDebugUnitTest :app:assembleDebug`
- `CIRCLE_SHA1` is set to the exact triggering GitHub commit SHA.

## Native targets and APK

Native targets:

- `lumen_milkdrop`
- `lumen_mic`
- `lumen_vulkan`

Required libraries:

- `lib/arm64-v8a/liblumen_milkdrop.so`
- `lib/arm64-v8a/liblumen_mic.so`
- `lib/arm64-v8a/liblumen_vulkan.so`
- `lib/arm64-v8a/liboboe.so`

APK path: `app/build/outputs/apk/debug/app-debug.apk`.

Expected GitHub artifact name: `lumen-presets-apk-<full-git-sha>`.

Artifact contents include:

- `app-debug.apk`
- `app-debug.apk.sha256`
- `build-metadata.txt`
- Available unit test reports

CircleCI replaces the intermediate signature, aligns it, and stores:

- `lumen-presets-artifacts/app-debug.apk`
- `lumen-presets-artifacts/app-debug.apk.sha256`
- `lumen-presets-artifacts/build-metadata.txt`

## Tag and provenance procedure

CircleCI verifies the requested SHA belongs to `origin/lumen-presets`, creates a unique temporary tag:

`lumen-ci-build-<pipeline-number>-<short-sha>`

It never overwrites an existing tag and polls the matching GitHub Actions workflow/run for the exact SHA. After successful retrieval and signing, it deletes only that temporary tag if its target remains the verified SHA.

## Signing and verification

CircleCI decodes the existing PKCS12 keystore into a restrictive temporary file. It aligns the intermediate APK with `zipalign`, signs with `apksigner` using password environment-variable references, verifies the final APK, and compares the APK certificate SHA-256 fingerprint with the configured keystore certificate.

The final APK must remain `com.lumen.viz` and preserve the existing version and signing identity.

## APK verification commands

GitHub Actions and CircleCI verify package ID, ARM64 library packaging, six shader assets, repository/APK shader SHA-256 equality, APK structure, and APK signature. CircleCI additionally checks ELF architecture and the four Vulkan JNI symbols.

Representative commands:

```bash
aapt dump badging app-debug.apk
apksigner verify --verbose --print-certs app-debug.apk
unzip -Z1 app-debug.apk
readelf -h liblumen_vulkan.so
llvm-nm -D liblumen_vulkan.so
sha256sum app-debug.apk
```

## Failure diagnosis

- Missing GitHub token: set `LUMEN_GITHUB_TOKEN`.
- Tag creation failure: verify contents write permission.
- Missing workflow/run: confirm workflow exists on the target commit and trigger tag matched.
- GitHub run failure: inspect uploaded test reports and workflow logs.
- Artifact missing: verify artifact name and commit provenance.
- Signing failure: verify the existing CircleCI signing variables and PKCS12 alias.
- APK verification failure: inspect package ID, ABI, assets, shader checksums, native libraries, and certificates.

## CircleCI API initiation example

Do not execute this request during source delivery.

```bash
curl -fSs -X POST \
  -H "Circle-Token: $CIRCLECI_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "branch": "lumen-presets",
    "parameters": {
      "build_lumen_presets": true,
      "lumen_presets_expected_sha": "<full-lumen-presets-sha>"
    }
  }' \
  https://circleci.com/api/v2/project/gh/arslandevpk/lumen-android/pipeline
```

Codex must verify the source and configure credentials before using this request.
