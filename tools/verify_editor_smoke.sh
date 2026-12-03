#!/usr/bin/env bash
# Exercise the packaged GPU editor and validate the artifacts from each new run.
set -euo pipefail

jar=${1:?usage: verify_editor_smoke.sh JAR LOG RUNS}
log=${2:?missing log file}
runs=${3:?missing run count}
if [[ "$runs" != 1 && "$runs" != 2 ]]; then
  printf 'RUNS must be 1 or 2\n' >&2
  exit 2
fi
artifact_path='build/test-visuals/editor-kit-smoke'
mkdir -p "$(dirname "$log")" build/editor-geometry-test "$artifact_path"
jar=$(realpath "$jar")
python3 tools/release_assets.py editor-kit build/editor-kit/LevelEditorKit-Java17.jar "$jar"
javac --release 17 -encoding UTF-8 -cp "$jar" -d build/editor-geometry-test \
  gpu-client/src/test/java/veil/gpu/EditorGeometryIdentityTest.java \
  gpu-client/src/test/java/veil/gpu/CitySceneReviewBundleTest.java \
  gpu-client/src/test/java/veil/gpu/EditorAssetCatalogTest.java
java -Djava.awt.headless=true -cp "$jar:build/editor-geometry-test" veil.gpu.EditorGeometryIdentityTest
java -Djava.awt.headless=true -cp "$jar:build/editor-geometry-test" veil.gpu.CitySceneReviewBundleTest

# Exercise classpath availability without checkout-only game assets.
catalog_classpath="$jar:$(realpath build/editor-geometry-test)"
catalog_run="$(mktemp -d "$PWD/build/editor-geometry-test/catalog-XXXXXX")"
(
  cd "$catalog_run"
  java -Djava.awt.headless=true -cp "$catalog_classpath" veil.gpu.EditorAssetCatalogTest
)

# Keep both launches in the same isolated working directory so the second run
# must create a fresh document path. Copy diagnostics back even if smoke fails.
working_dir=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/malefic-editor-XXXXXX")
working_dir=$(cd "$working_dir" && pwd -P)
collect_evidence() {
  if [[ -d "$working_dir/$artifact_path" ]]; then
    cp -R "$working_dir/$artifact_path/." "$artifact_path/"
  fi
  rm -rf -- "$working_dir"
}
trap collect_evidence EXIT

seed=20261020
required_markers=(
  EDITOR_CITY_PARTS_OPENGL
  EDITOR_CITY_PILOT_ROUNDTRIP
  EXTERNAL_EDITOR_KIT_GPU_IMPORT
  PSX_HORROR_UI_EDITOR_RENDER
  LIVE_WATER_EDITOR_GPU_EDIT
  LIVE_WATER_EDITOR_REVISION_GUARD
  LIVE_WATER_EDITOR_GPU_UNDO
  LIVE_WATER_EDITOR_GPU_COPY
  AUTHORED_WATER_ROOF_OCCLUSION
  AUTHORED_WATER_DEPTH_REFRACTION
)
required_files=(
  "seed-$seed/layout-1/city-A.properties"
  "seed-$seed/city-A.water"
  gpu-editor-authored-roof-no-water.png
  gpu-editor-authored-roof-with-water.png
  gpu-editor-authored-roof-refracted.png
  gpu-standalone-editor-water-before.png
  gpu-standalone-editor-water-after.png
  gpu-standalone-editor-water-moved.png
  gpu-standalone-editor-water-undone.png
  gpu-standalone-editor-water-copied.png
  gpu-standalone-editor-water-copy-undone.png
  gpu-standalone-editor-live-viewport.png
)

for ((index = 1; index <= runs; index++)); do
  run_log="$log"
  if (( index == 2 )); then
    run_log="${log%.log}-repeat.log"
  fi
  (
    cd "$working_dir"
    xvfb-run -a -s '-screen 0 1280x720x24 +extension GLX' \
      timeout 150s java -jar "$jar" --editor-smoke --seed="$seed"
  ) | tee "$run_log"
  test "$(grep -c '^EDITOR_SMOKE_ARTIFACTS=' "$run_log")" -eq 1
  run_dir=$(sed -n 's/^EDITOR_SMOKE_ARTIFACTS=//p' "$run_log")
  case "$run_dir" in
    "$working_dir/$artifact_path"/run-*) ;;
    *) printf 'Editor smoke output escaped its test artifact root: %s\n' "$run_dir" >&2; exit 1 ;;
  esac
  evidence=()
  for marker in "${required_markers[@]}"; do
    grep -Eq "^PASS $marker([[:space:]]|$)" "$run_log"
  done
  for relative in "${required_files[@]}"; do
    test -s "$run_dir/$relative"
    evidence+=("$run_dir/$relative")
  done
  if (( index == 1 )); then
    first_dir="$run_dir"
    first_hashes=$(sha256sum "${evidence[@]}")
  else
    test "$run_dir" != "$first_dir"
    printf '%s\n' "$first_hashes" | sha256sum --status -c
    printf 'PASS EDITOR_SMOKE_REPEAT_ISOLATION %s %s\n' "$first_dir" "$run_dir"
  fi
done
