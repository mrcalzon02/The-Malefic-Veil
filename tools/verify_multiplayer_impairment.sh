#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 4 || ! $3 =~ ^(0|50|100|150)$ || ! $4 =~ ^(0|1|3)$ ]]; then
  echo 'Usage: verify_multiplayer_impairment.sh APP EVIDENCE RTT_MS LOSS_PERCENT' >&2
  exit 2
fi

app=$(realpath "$1")
[[ -f "$app/MaleficVeil.jar" ]]
mkdir -p "$2"
evidence=$(realpath "$2")
profile=$(mktemp -d)
trap 'rm -rf -- "$profile"' EXIT
java="${JAVA_HOME:?Set JAVA_HOME to the Java 17 toolchain}/bin/java"
[[ -x "$java" ]]

# Only the isolated namespace's loopback can see the qdisc or test sockets.
# The Java processes run as the workflow user, without the setup privileges.
sudo -n unshare --net -- bash -s -- "$app" "$evidence" "$profile" "$java" \
  "$(id -un)" "$3" "$4" <<'NAMESPACE' 2>&1 | tee "$evidence/network.log"
set -euo pipefail
export LC_ALL=C
app=$1 evidence=$2 profile=$3 java=$4 runner=$5 rtt=$6 loss=$7
ip link set lo up
[[ $(ip -o link show | wc -l) == 1 ]]
printf 'targetRttMs=%s\nrandomPacketLossPercent=%s\n' "$rtt" "$loss"

if (( rtt || loss )); then
  options=()
  if (( rtt )); then options+=(delay "$((rtt / 2))ms"); fi
  if (( loss )); then options+=(loss random "$loss%"); fi
  tc qdisc replace dev lo root netem "${options[@]}"
fi

calibration=$(ping -n -q -c 10 -W 2 -i .2 127.0.0.1)
printf '%s\n' "$calibration"
awk -F' = ' -v target="$rtt" '/^rtt / {
  split($2, measured, "/"); calibrated = (measured[1] >= target * .90 && measured[1] <= target + 20)
} END { exit !calibrated }' <<< "$calibration"
tc -s -j qdisc show dev lo | tee "$evidence/queue-before.json"

cd "$app"
run_test() {
  local test=$1 log=$2
  shift 2
  timeout --kill-after=5s 150s runuser -u "$runner" -- "$java" \
    -Djava.awt.headless=true "-Duser.home=$profile" -cp MaleficVeil.jar "$test" "$@" |
    tee "$evidence/$log"
}
trap 'tc -s -j qdisc show dev lo > "$evidence/queue-after.json"' EXIT
run_test veil.DedicatedHostLoadTest dedicated.log --players=4 --seconds=30 "--evidence=$evidence"
grep -q '^PASS DEDICATED_HOST_LOAD peers=4 .* coldRestores=4 .* loopbackTLS=true$' "$evidence/dedicated.log"
run_test veil.CityFloorLanTest city-floor.log
grep -q '^PASS CityFloorLanTest: ' "$evidence/city-floor.log"
run_test veil.CombatEngagementLanTest combat-engagement.log
grep -q '^PASS COMBAT_ENGAGEMENT_MATRIX engagements=84 .* signedTLS=true$' "$evidence/combat-engagement.log"
tc -s -j qdisc show dev lo | tee "$evidence/queue-after.json"
trap - EXIT

if (( rtt || loss )); then
  jq -en --slurpfile before "$evidence/queue-before.json" \
    --slurpfile after "$evidence/queue-after.json" --argjson loss "$loss" '
    ($before[0][] | select(.kind == "netem")) as $first
    | ($after[0][] | select(.kind == "netem")) as $last
    | $last.packets > $first.packets
      and (if $loss > 0 then $last.drops > $first.drops else $last.drops == $first.drops end)
  '
fi
printf 'PASS PACKAGED_HOST_IMPAIRMENT targetRttMs=%s randomPacketLossPercent=%s\n' "$rtt" "$loss"
NAMESPACE
