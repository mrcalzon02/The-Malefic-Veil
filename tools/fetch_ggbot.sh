#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
archive=assets/game/ggbot/psx-style-cars.zip
source_url=https://opengameart.org/sites/default/files/psx_style_cars_by_ggbot_august2023.zip
digest=db67b0b0fbaa02454a5d000dc9ec1cc53f360e8f41ab44f3fb1c7e8f71e699e4

verify() {
  printf '%s  %s\n' "$digest" "$1" | sha256sum --check
}

if [[ -f "$archive" ]]; then
  verify "$archive"
  exit
fi

mkdir -p "$(dirname "$archive")"
download=$(mktemp "$(dirname "$archive")/.psx-style-cars-XXXXXX")
trap 'rm -f -- "$download"' EXIT
curl --fail --location --retry 3 --retry-all-errors --retry-max-time 180 \
  --connect-timeout 20 --max-time 90 --silent --show-error "$source_url" --output "$download"
verify "$download"
mv -- "$download" "$archive"
