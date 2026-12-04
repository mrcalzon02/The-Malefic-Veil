# Authored PSX character models in the local game

Finish the local bake before launching the game. From the repository root,
run Blender 5.0 with the following command.

~~~powershell
& 'C:/Program Files/Blender Foundation/Blender 5.0/blender.exe' -b --factory-startup -t 3 --python-exit-code 1 --python tools/prepare_psx_characters.py
~~~

The converter reads the existing ignored
`assets/private/quality-references/characters.zip`. Use the same command with
`-- --archive 'D:/path/to/Characters_psx_1.2.zip'` to select another copy of
that archive. The converted files and source hashes are recorded in
`build/runtime-characters/manifest.json`. The game loads the cast from that
checkout path or from `~/.malefic-veil/runtime-characters` for installed and
portable launches. Put the ten generated GLBs and the manifest directly in
that user directory. For character review, pin the complete cast directory so
an incomplete profile stops the launch with the missing model names.

Desktop play requires all ten selected Characters PSX 1.2 models. The Warden
uses Police 17. The editor and dedicated host can start without the cast.

```powershell
$cast = Join-Path $env:USERPROFILE '.malefic-veil/runtime-characters'
java "-Dveil.psx.cast=$cast" -jar MaleficVeil.jar
java "-Dveil.psx.cast=$cast" -cp MaleficVeil.jar veil.PlayableRoleReviveLanTest --authored-cast
```

The role fixture verifies five distinct textured PSX meshes when a cast is
present, then exercises signed role selection, combat and station revival.
Both observers in a visual acceptance session use the complete local cast.

The [creator's Characters PSX 1.2 listing](https://elbolilloduro.itch.io/characters-psx)
allows use in games and prohibits re-uploading the asset files, including
modified copies. Install the ZIP from that source for a fresh checkout and
keep its FBXs, PNGs, and standalone GLBs in ignored local directories.

The import uses the original authored standing posture and 512×512 UV atlases.
Baked transforms place the feet at the renderer's ground level and orient the
characters forward. Seven of the selected source files have weighted rigs
with two identical source keys. The Harrower, Devourer and Wailer have no
skeleton in the source's Rig folder. The exact Drive archive's SHA-256 matches
the conversion manifest. The Warden, Stitcher and Confessor now have authored
idle and walk clips on their existing weighted rigs.

| Faction | Selected role | Exact model under `Models/No-Rig/` |
| --- | --- | --- |
| Unraveled | Warden | `Male/Character_17_Police.fbx` |
| Unraveled | Stitcher | `Female/Character_23_Female_Doctor.fbx` |
| Unraveled | Hollow | `Male/Character_31.fbx` |
| Penitent | Confessor | `Killer_M/Character_Killer_03.fbx` |
| Penitent | Flagellant | `Killer_M/Character_Killer_06.fbx` |
| Penitent | Votary | `Killer_M/Character_Killer_09.fbx` |
| Begotten | Harrower | `Killer_M/Character_Monster_02.fbx` |
| Begotten | Devourer | `Killer_M/Character_Monster_05.fbx` |
| Begotten | Mourner | `Killer_M/Character_Monster_08.fbx` |

| Live Lost enemy | Exact model under `Models/No-Rig/Killer_M/` |
| --- | --- |
| Drifter | `Character_Monster_02.fbx` |
| Stalker | `Character_Monster_05.fbx` |
| Wailer | `Character_Monster.fbx` |
| Brute | `Character_Monster_08.fbx` |

The Lost use the host-supplied archetype. Faction NPCs draw from their faction
and role. Remote players use the existing cast entry for the canonical appearance
ID supplied by the host. This assigns model identity and leaves role eligibility
and combat rules to the host. Legacy LAN hosts still use class-to-model mapping.
A Begotten player's render ID stays distinct from the Lost enemy using the same
source geometry.

## Local weighted motion

The converted bodies use the original geometry, UVs and 512 × 512 textures.
Their optional motion files are `psx-unraveled-warden-motion.glb`,
`psx-unraveled-medic-motion.glb` and `psx-penitent-confessor-motion.glb`.
Put a reviewed file beside its static model in the same cast directory.
A client that has the static body alone still displays that selected body.
The game checks the bind geometry and atlas before loading the motion file.

The [motion authoring tool](../tools/prepare_psx_character_motion.py) creates
the editable Blender file, GLB, and local inspection outputs under
`build/candidates/psx-warden-motion`, `build/candidates/psx-stitcher-motion` and
`build/candidates/psx-confessor-motion`. Run it in Blender 5 from the checkout.
The default character is Warden. Pass `-- --character stitcher` or
`-- --character confessor` to select either additional role. Add `--inspect`
after the separator to reimport the exact export and render the inspection
views. For local verification, copy the reviewed Stitcher output
`psx-unraveled-medic.glb` beside the static model under the name
`psx-unraveled-medic-motion.glb`.

The host supplies an idle phase or a walk phase based on accepted travel.
OpenGL and Java2D use the same sampled pose meshes. A reviewed pose or held-item
attachment on a different character body does not establish acceptance for the
authored PSX actor.

The Hollow study remains on the selected static body. Its first walking export
fell below the runtime pose envelope. A more upright attempt exceeded the
source rig's right leg reach and stopped before export.

## Local Harrower rig

The selected Harrower remains the original `Killer_M/Character_Monster_02.fbx` body. The [rig tool](../tools/prepare_psx_harrower_rig.py) adds skin weights and idle and walk clips while preserving the 822-triangle bind mesh, scale, UVs and 512 × 512 atlas.

~~~powershell
& 'C:/Program Files/Blender Foundation/Blender 5.0/blender.exe' -b --factory-startup -t 3 --python-exit-code 1 --python tools/prepare_psx_harrower_rig.py -- --knee-study
~~~

The tool writes the third revision under `build/candidates/psx-harrower-rig/attempt-3/`. Add `--inspect` after `--knee-study` to reimport the exact GLB and render the inspection views. In an isolated local profile, the optional `psx-begotten-harrower-motion.glb` sits beside the original static conversion. Two authenticated observers agreed on host-driven walk and idle poses in the packaged client. The authored 0.68 m gait applies after Harrower selection. Slope, stair and final animation review remain open. Keep the candidate and its renders in local review directories.
