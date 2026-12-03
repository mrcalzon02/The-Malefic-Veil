# The Malefic Veil — long-running dedicated host (development gate)

**Status:** functional headless Java 17 prototype host with persistent *single-city arena* world overlays, low-frequency autosave, admin console, hashed LAN identities, PvP structure damage and offline raid grace. This is **not** a vetted internet service or a fully streamed continental MMORPG. The continent generation and population records are macro blueprints; characters and vehicles still play in the 132×132 city sector.

## Host and persistence

Build from the repository root with JDK 17 and Python 3. Create the server identity once, then retain the identity and save directories together when moving a host.

```sh
python tools/build_server.py
java -cp build/dedicated-server.jar hbnet.Setup server-network
java -Djava.awt.headless=true -Dveil.secure=server-network -Dveil.bind=127.0.0.1 \
     -Dveil.offlineGraceMinutes=30 -jar build/dedicated-server.jar 7777 20261020 server-data
```

The dedicated entry point defaults to loopback. `veil.secure` enables TLS with a pinned server fingerprint and a signed installation identity. The legacy plaintext path is restricted to trusted local addresses. Select a reachable private bind for physical LAN testing. Public hosting still requires the release gates below. See the current host setup and identity backup procedure. [Dedicated server commands](network/DEDICATED_SERVER.md)

The host saves every 60 seconds and on graceful close. `host-ledger.current` commits the matched `realm.dat` and `accounts.dat` from one verified generation. The realm stores devices, ownership, vehicles, cargo, pickups and NPCs. Accounts store carried inventory, skills and progression. `host-ledger.previous` allows recovery from a damaged generation. A save with incompatible world rules or collision can block startup. Retain complete save directories for rollback so the ledger and its referenced files stay together.

Each persistent save directory supports one running host, including the default `server-data` directory. A second host reports that the saved world is busy even when it uses another port. Stop every older process using the directory before starting the upgraded host, then keep the existing lock file with the save directory.

Realm V13 commits city salvage, wilderness depletion and regeneration alongside the corresponding player and bot inventories. The host reads prior realm formats and imports the legacy wilderness and AI inventory journals when opening an older save. For rollback to a prior host, restore the coherent save directory taken before the upgrade.

A stocked freight laydown uses Realm V14 to save its owned freight alongside the same player and truck accounts. Empty laydowns retain the V13 format. To roll back to a host that only understands V13, open a coherent save taken before the first stocked laydown.

`moderation.properties` persists allowlist and ban decisions separately; `audit.log` appends timestamped administrative actions and connection events. Backup `server-data/` outside the game process as well. The single rotating `.bak` is not a historical retention policy. For a 24/7 service use a filesystem with atomic rename, persistent storage, off-machine backups, dedicated unprivileged service identity, disk monitoring and crash-loop bounds.

## Console administration

| Command | Behavior |
|---|---|
| `status`, `players` | Print uptime, connected peers, entity counts and stable account IDs |
| `save` | Synchronously write/read-back verified world snapshot |
| `kick <peer-id>` | Disconnect an active peer |
| `ban <account-id>`, `unban <account-id>` | Persist ban; active matching account is kicked |
| `allow <account-id>`, `deny <account-id>` | Modify persistent allowlist membership |
| `allowlist on`, `allowlist off` | Control authenticated admission to dedicated mode |
| `shutdown` | Close listener and connections; save world before exit |

Console commands are available through local standard input. The secure listener verifies the signed identity before allocating a game session. The host rejects duplicate active accounts, unauthorized entries, oversized lines and more than 120 gameplay commands per second per connection. Game-scaled performance, representative external connections, flood resilience, moderation appeals and administrative rollback require further testing.

Secure accounts derive from the installation public key. For two-player local testing use separate client profiles with separate identities. Legacy trusted-LAN accounts derive from endpoint-specific secrets. Keep those secrets private and preserve the original address spelling and port when testing legacy save recovery. Session and account migration across identity types remains open.

## Reviewed City A scene selection

A named saved world can pin a reviewed City A edit in `city-A.selection`.
The editor can review a material swap or widen the reference shop's south doorway
from 1 m to 2 m while keeping the west jamb and 2.10 m of head clearance.
Existing facade receipts stay readable. The host verifies the world ID, seed,
layout, seeded plot recipe, and the derived opening recipe when it starts.

Selected worlds use protocol v5. The client derives and checks the same ready-to-play
world, acknowledges the exact selection before admission, and echoes the revision
when ready. Clients on protocol v3 or v4 can still join seeded worlds. A running
host serves the scene it verified at startup.

To restore the narrow doorway, save and stop the host, then clear or replace the
opening review in the editor. The current saved realm must fit the narrower
collision before the editor changes the selection. If a vehicle occupies the
doorway, reopen the widened world, move it clear, save, and stop the host before retrying.

## Human player appearance

Clients that negotiate floor-aware poses can also request `ACTOR_STYLE|1`. The host
then sends roster faction, role and appearance IDs with each human peer pose.
The host derives these values from faction enrollment and equipped class.
Clients with actor style can negotiate `ACTOR_MOTION|1` to receive an idle
or walk phase in the same snapshot. The host advances the walk cycle from
accepted movement. Older clients continue to receive their original pose packets.

## Offline base vulnerability

- Build ownership is bound to the hashed authenticated account ID, not the ephemeral socket player number.
- While an owner is online, a base can take PvP damage. On last logout, **the base remains vulnerable for 30 minutes by default**, preventing instant logoff-shield abuse.
- After the configurable `veil.offlineGraceMinutes` window, PvP damage to owner-authenticated devices is denied. The shooter spends the fired round and receives a `SHIELDED` combat receipt.
- The first owner rejoin immediately disables offline protection. UTC logout timestamps persist across clean restarts. A crash that persisted an online owner resets grace from startup, avoiding a sudden unannounced opening.
- Guest-built structures are not eligible for durable ownership and cannot be made protected by guessing a disconnected peer ID. Structure damage obeys the same server authority checks as the rest of combat.

**Open balance questions:** configurable scheduled raid windows, team/clan owner rules, explicit one-way siege declaration, long-abandoned territory reclamation, allowed structure repairs, controlled demolition and decay, PvE/environmental damage rules, anti-alt exploitation, rollback after exploit, and a player-visible shield countdown. The current rule protects the small prototype's device layer; it is not yet a generalized multistory building/territory claim system.

## Vehicles

The car vertical slice is playable via `Q` to enter/exit a nearby car; `W/S` throttle/reverse, `A/D` steer. Drivers cannot fire/build, spoof car coordinates or switch occupancy without the host. Cars use real source-licensed Kenney truck GLB geometry, fuel, capped acceleration/speed, collision damage, seat occupancy and emergency disconnect cleanup. Host snapshots replicate car pose; surviving vehicles and fuel persist. Car refueling, repairs, passengers, cargo, wreck recovery, traffic AI, terrain-dependent traction, traffic sound and intercity travel are subsequent gates.

## Example systemd unit (Linux, adapt paths and account)

```ini
[Unit]
Description=The Malefic Veil dedicated host
After=network-online.target
Wants=network-online.target
StartLimitIntervalSec=300
StartLimitBurst=3

[Service]
Type=simple
User=malefic
Group=malefic
WorkingDirectory=/srv/malefic-veil
ExecStart=/usr/bin/java -Djava.awt.headless=true -Dveil.secure=server-network -Dveil.bind=127.0.0.1 -Dveil.offlineGraceMinutes=30 -jar build/dedicated-server.jar 7777 20261020 server-data
Restart=on-failure
RestartSec=10
TimeoutStopSec=40
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ReadWritePaths=/srv/malefic-veil/server-data
StandardInput=null

[Install]
WantedBy=multi-user.target
```

The service manager—not the JVM—keeps a process alive across an unexpected exit. Because standard input is disabled, interactive administration is not available via this example unit; use an attached console during development, or implement a separately authenticated local admin socket before production. SIGTERM invokes the shutdown hook; also schedule independent snapshots/retention and test restore on a staging machine. A detached server on someone's personal computer is not automatically online 24/7.

## Required release gates

1. **World streaming:** map parcel world coordinates into stable collision sectors, materialize continent terrain/coast/roads/plots and generated world buildings, stream only interest-radius chunks, maintain 3D protected masks and all city connections. The new `ContinentPopulation` gives deterministic city/wilderness player and NPC spawn candidates, not active actors in those sectors.
2. **Identity and network:** verify signed TLS admission, reconnect, account custody, bans, rate and concurrency limits, protocol compatibility and vehicle interpolation over representative connections.
3. **Persistence:** verify paired inventory and world recovery, team claims, construction across supported chunks, backup retention and crash consistency under disk failure, interrupted saves and version migration.
4. **QoL/administration:** claim/upkeep preview and raid timers visible in UI; dedicated console/API permission roles, player reports/appeals, kick reason, audit search, rollback, moderation tooling, server metrics/alarms and graceful maintenance windows.
5. **Real hosting acceptance:** minimum 4–16 clients, 2+ hour soak, loss/latency/load injection, full host restart and reconnect without duplication, no item/device corruption, real human desktop traversal/vehicle tests and explicit operator signoff.


## Verification history

The October 28 strict-TLS fixture recorded certificate pin failures in its environment. The December 3 Java 17 release-package fixture exercised signed TLS and exact cold restore with up to 16 loopback clients. The Ubuntu/Windows host matrix also passed the four-player dedicated fixture at `c6232af`. The local and simulated network results need physical LAN and external-connection acceptance. [October receipt](network/TEST_RECEIPTS.md) · [December host matrix](https://github.com/mrcalzon02/The-Malefic-Veil/actions/runs/47168154933) · [Current release plan](DEVELOPMENT_PLAN_TO_1_0.md)
