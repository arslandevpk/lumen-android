#!/usr/bin/env bash
set -euo pipefail

repo="arslandevpk/lumen-android"
api="https://api.github.com"
workflow="lumen-presets-build.yml"
work_dir="$(mktemp -d)"
artifact_dir="$PWD/lumen-presets-artifacts"
created_tag=""
verified_sha=""
cleanup_tag_on_exit=true

cleanup() {
  if [[ -n "$created_tag" && "$cleanup_tag_on_exit" == true ]]; then
    local target
    target="$(curl -sS -H "Authorization: Bearer ${LUMEN_GITHUB_TOKEN:-}" \
      "$api/repos/$repo/git/ref/tags/$created_tag" 2>/dev/null | jq -r '.object.sha // empty')"
    if [[ "$target" == "$verified_sha" ]]; then
      curl -sS -o /dev/null -X DELETE \
        -H "Authorization: Bearer ${LUMEN_GITHUB_TOKEN:-}" \
        "$api/repos/$repo/git/refs/tags/$created_tag" || true
      echo "Temporary tag cleanup attempted: $created_tag"
    fi
  fi
  rm -rf -- "$work_dir"
}
trap cleanup EXIT

: "${LUMEN_GITHUB_TOKEN:?Set LUMEN_GITHUB_TOKEN in CircleCI with contents/actions read/write scope}"
if [[ -n "${CIRCLE_TAG:-}" ]]; then
  echo "Tag-triggered CircleCI pipelines are not allowed to orchestrate lumen-presets builds." >&2
  exit 1
fi
if [[ "${BUILD_LUMEN_PRESETS:-false}" != "true" ]]; then
  echo "lumen-presets build parameter is false; no remote build was started."
  exit 0
fi
if [[ "${CIRCLE_BRANCH:-}" != "lumen-presets" ]]; then
  echo "Build requested outside the lumen-presets branch." >&2
  exit 1
fi

git fetch origin refs/heads/lumen-presets:refs/remotes/origin/lumen-presets >/dev/null
verified_sha="${CIRCLE_SHA1:-}"
if [[ -z "$verified_sha" ]]; then
  verified_sha="$(git rev-parse HEAD)"
fi
if [[ -n "${LUMEN_PRESETS_EXPECTED_SHA:-}" ]]; then
  if [[ "$verified_sha" != "$LUMEN_PRESETS_EXPECTED_SHA" ]]; then
    echo "Requested SHA $LUMEN_PRESETS_EXPECTED_SHA does not match pipeline SHA $verified_sha." >&2
    exit 1
  fi
fi
git merge-base --is-ancestor "$verified_sha" "origin/lumen-presets"
test "$(git rev-parse "$verified_sha^{commit}")" = "$verified_sha"

short_sha="${verified_sha:0:12}"
tag="lumen-ci-build-${LUMEN_PIPELINE_NUMBER#p}-${short_sha}"
status="$(curl -sS -o "$work_dir/tag.json" -w "%{http_code}" \
  -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
  "$api/repos/$repo/git/ref/tags/$tag")"
if [[ "$status" != "404" ]]; then
  echo "Temporary build tag already exists or could not be queried: $tag" >&2
  exit 1
fi

json_tag="$(jq -n --arg ref "refs/tags/$tag" --arg sha "$verified_sha" \
  '{ref:$ref, sha:$sha}')"
status="$(curl -sS -o "$work_dir/create-tag.json" -w "%{http_code}" \
  -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  -H "Content-Type: application/json" \
  -d "$json_tag" \
  "$api/repos/$repo/git/refs")"
if [[ "$status" != "201" ]]; then
  echo "Could not create temporary build tag $tag (HTTP $status)." >&2
  exit 1
fi
created_tag="$tag"

run_id=""
for attempt in $(seq 1 60); do
  curl -sS \
    -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
    "$api/repos/$repo/actions/runs?head_sha=$verified_sha&event=push&per_page=20" \
    > "$work_dir/runs.json"
  run_id="$(jq -r --arg tag "$tag" --arg sha "$verified_sha" \
    '.workflow_runs[]? | select(.head_sha==$sha) | select(.display_title==("Lumen "+$tag)) | .id' \
    "$work_dir/runs.json" | head -n1)"
  if [[ -n "$run_id" && "$run_id" != "null" ]]; then
    break
  fi
  sleep 15
done
if [[ -z "$run_id" ]]; then
  echo "Timed out locating GitHub Actions run for $tag and $verified_sha." >&2
  exit 1
fi

result=""
for attempt in $(seq 1 200); do
  curl -sS -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
    "$api/repos/$repo/actions/runs/$run_id" > "$work_dir/run.json"
  status="$(jq -r '.status // empty' "$work_dir/run.json")"
  result="$(jq -r '.conclusion // empty' "$work_dir/run.json")"
  if [[ "$status" == "completed" ]]; then
    break
  fi
  sleep 15
done
if [[ "$result" != "success" ]]; then
  echo "GitHub Actions run $run_id ended with status '${status:-unknown}' and conclusion '${result:-unknown}'." >&2
  exit 1
fi

curl -sS -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
  "$api/repos/$repo/actions/runs/$run_id/artifacts?per_page=100" \
  > "$work_dir/artifacts.json"
artifact_id="$(jq -r --arg name "lumen-presets-apk-$verified_sha" \
  '.artifacts[]? | select(.name==$name and .expired==false) | .id' \
  "$work_dir/artifacts.json" | head -n1)"
if [[ -z "$artifact_id" ]]; then
  echo "Missing artifact lumen-presets-apk-$verified_sha for run $run_id." >&2
  exit 1
fi

curl -fLsS \
  -H "Authorization: Bearer $LUMEN_GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  "$api/repos/$repo/actions/artifacts/$artifact_id/zip" \
  -o "$work_dir/artifact.zip"
mkdir -p "$artifact_dir"
mkdir -p "$work_dir/download"
for entry in app-debug.apk build-metadata.txt app-debug.apk.sha256; do
  unzip -p "$work_dir/artifact.zip" "$entry" > "$work_dir/download/$entry"
done
meta="$work_dir/download/build-metadata.txt"
grep -Fx "git_sha=$verified_sha" "$meta"
grep -Fx "triggering_tag=$tag" "$meta"
grep -Fx "github_run_id=$run_id" "$meta"
test "$(cut -d' ' -f1 "$work_dir/download/app-debug.apk.sha256")" = "$(sha256sum "$work_dir/download/app-debug.apk" | cut -d' ' -f1)"
intermediate="$work_dir/download/app-debug.apk"
test -s "$intermediate"

: "${LUMEN_KEYSTORE_BASE64:?Set LUMEN_KEYSTORE_BASE64 in CircleCI}"
: "${LUMEN_KEYSTORE_PASSWORD:?Set LUMEN_KEYSTORE_PASSWORD in CircleCI}"
: "${LUMEN_KEY_ALIAS:?Set LUMEN_KEY_ALIAS in CircleCI}"
umask 077
keystore="$work_dir/lumen-release.p12"
printf '%s' "$LUMEN_KEYSTORE_BASE64" | base64 --decode > "$keystore"
unset LUMEN_KEYSTORE_BASE64

android_home="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
test -n "$android_home"
sdkmanager "build-tools;35.0.0" "ndk;27.2.12479018"
build_tools="$android_home/build-tools/35.0.0"
aapt="$build_tools/aapt"
zipalign="$build_tools/zipalign"
apksigner="$build_tools/apksigner"
test -x "$zipalign" && test -x "$apksigner" && test -x "$aapt"

aligned="$work_dir/app-debug-aligned.apk"
"$zipalign" -f -P 16 4 "$intermediate" "$aligned"
final="$artifact_dir/app-debug.apk"
"$apksigner" sign \
  --ks "$keystore" \
  --ks-pass env:LUMEN_KEYSTORE_PASSWORD \
  --ks-key-alias "$LUMEN_KEY_ALIAS" \
  --key-pass env:LUMEN_KEYSTORE_PASSWORD \
  --out "$final" \
  "$aligned"
"$apksigner" verify --verbose --print-certs "$final"

keystore_cert="$work_dir/keystore-cert.txt"
keytool -exportcert -rfc \
  -keystore "$keystore" \
  -storetype PKCS12 \
  -storepass:env LUMEN_KEYSTORE_PASSWORD \
  -alias "$LUMEN_KEY_ALIAS" \
  > "$keystore_cert"
keystore_fp="$(openssl x509 -in "$keystore_cert" -noout -fingerprint -sha256 \
  | sed 's/^.*=//' | tr '[:upper:]' '[:lower:]' | tr -d ':')"
apk_cert="$("$apksigner" verify --print-certs "$final" 2>&1 \
  | sed -n 's/.*SHA-256 digest: *//p' | head -n1 \
  | tr '[:upper:]' '[:lower:]' | tr -d ':')"
test -n "$apk_cert"
test "$apk_cert" = "$keystore_fp"

package_id="$("$aapt" dump badging "$final" | awk -F"'" '/^package: name=/{print $2}')"
test "$package_id" = "com.lumen.viz"
entries="$(unzip -Z1 "$final")"
for lib in liblumen_milkdrop.so liblumen_mic.so liblumen_vulkan.so libcapture.so liboboe.so libc++_shared.so; do
  if grep -Fx "lib/arm64-v8a/$lib" <<<"$entries" >/dev/null; then
    echo "Verified native library: $lib"
  elif [[ "$lib" == "libc++_shared.so" ]]; then
    echo "C++ shared runtime is not dynamically linked"
  else
    echo "Missing required native library: $lib" >&2
    exit 1
  fi
done

for shader in \
  fullscreen.vert.spv \
  nebula_tunnel.frag.spv \
  liquid_ferrofluid.frag.spv \
  synthwave_horizon.frag.spv \
  particle_ocean.vert.spv \
  hyperspace.frag.spv \
  particle_ocean.frag.spv; do
  grep -Fx "assets/vulkan/$shader" <<<"$entries" >/dev/null
  repo_sha="$(sha256sum "assets/vulkan/$shader" | awk '{print $1}')"
  apk_sha="$(unzip -p "$final" "assets/vulkan/$shader" | sha256sum | awk '{print $1}')"
  test "$repo_sha" = "$apk_sha"
done

mkdir -p "$work_dir/native"
for lib in liblumen_milkdrop.so liblumen_mic.so liblumen_vulkan.so libcapture.so liboboe.so; do
  unzip -p "$final" "lib/arm64-v8a/$lib" > "$work_dir/native/$lib"
done
"$android_home/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" \
  -h "$work_dir/native/liblumen_vulkan.so" | grep -E "Class:.*ELF64|Machine:.*AArch64"
for symbol in \
  Java_com_lumen_viz_ui_VulkanNative_create \
  Java_com_lumen_viz_ui_VulkanNative_resize \
  Java_com_lumen_viz_ui_VulkanNative_render \
  Java_com_lumen_viz_ui_VulkanNative_destroy; do
  llvm_nm="$android_home/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
  "$llvm_nm" -D "$work_dir/native/liblumen_vulkan.so" | grep "$symbol" >/dev/null
done

sha256sum "$final" > "$artifact_dir/app-debug.apk.sha256"
cat > "$artifact_dir/build-metadata.txt" <<EOF
repository=$repo
branch=lumen-presets
git_sha=$verified_sha
github_actions_run_id=$run_id
circleci_pipeline_number=${LUMEN_PIPELINE_NUMBER#p}
circleci_build_num=${CIRCLE_BUILD_NUM:-unknown}
temporary_tag=$tag
application_id=com.lumen.viz
abi=arm64-v8a
signing=CircleCI persistent PKCS12 identity
EOF

cleanup_tag_on_exit=true
echo "CircleCI lumen-presets build orchestration completed for $verified_sha."
