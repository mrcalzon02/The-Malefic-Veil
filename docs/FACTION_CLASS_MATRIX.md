# Three factions × three exclusive classes

Faction, character appearance and mechanical class are distinct. Each class belongs to one faction. The host persists faction membership and checks eligibility when a player selects or uses a class. Legacy abilities keep IDs 0–3. Harrower uses a separate named role on compatible hosts.

| Faction | Class | Gameplay identity | Current status |
|---|---|---|---|
| The Unraveled | Warden | Defensive devices and hardpoints | Existing Warden ability ID 0 |
| The Unraveled | Stitcher | Improvised recovery and healing | Existing Medic ability ID 1 |
| The Unraveled | Hollow | Invisibility / concealment | Existing Shade ability ID 2 |
| The Penitent | Confessor | Sanity and psychic repulsion | Existing Occultist ability ID 3 |
| The Penitent | Flagellant | Pain-for-power risk and melee pressure | Concept only |
| The Penitent | Votary | Group rites and ritual support | Concept only |
| The Begotten | Harrower | Stalking, fear and prey isolation | Skitter, Scent of Fear and Listening Horror are playable. The Long Hunt is in development. |
| The Begotten | Devourer | Durability, feeding and brutal assault | Concept only |
| The Begotten | Mourner | Dread fields and corrupted ground | Concept only |

The launcher shows three classes for the chosen faction. Unimplemented roles are labeled **COMING SOON**. Players can optionally load their locally converted [selected Characters PSX cast](PSX_CHARACTERS_RUNTIME.md).

## Non-negotiable multiplayer completion gate

Harrower selection travels as a named role and requires an authenticated Begotten account. The host supplies the canonical appearance and saves the explicit selection and remaining cooldown. Existing accounts keep their original classes. Use the same host acknowledgment and faction eligibility rules when implementing the remaining roster. Verify both the new and legacy client paths.

Skitter follows the host's ground collision and stops at walls, blocked openings and stairs. The selected Begotten bodies have distinct player and Lost enemy render identities. Test final locomotion, PvP silhouette recognition, audio cues and faction spawning through the shipped client.

Scent of Fear gives a Harrower one view-relative direction to the closest eligible hostile below 30 sanity within 14 m. The host samples every two seconds and checks floors and solid cover. The cue carries a direction only and appears on compatible clients after host acknowledgment.

Ctrl+F starts Listening Horror for five seconds. The host sends direction sectors for eligible moving enemies within 9 m, including concealed Hollow movement, in pulses spaced 1.5 seconds apart. The 26-second cooldown survives a reconnect to the running host and resets when the process restarts.

## Acceptance

The registry, faction menu and Harrower primary passed portable runtime verification. The [1.0 development plan](DEVELOPMENT_PLAN_TO_1_0.md#i3-readiness--december-3-2026) tracks the remaining roster, abilities, animation, balance and installed playtests.
