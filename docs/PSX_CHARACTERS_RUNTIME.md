# Selected PSX character models in the local game

Finish the local bake before launching the game. From the repository root,
run Blender 5.0 with the following command.

~~~powershell
& 'C:/Program Files/Blender Foundation/Blender 5.0/blender.exe' -b --factory-startup -t 3 --python-exit-code 1 --python tools/prepare_psx_characters.py
~~~

The converter reads the existing ignored
`assets/private/quality-references/characters.zip`. Use the same command with
`-- --archive 'D:/path/to/Characters_psx_1.2.zip'` to select another copy of
that archive. The generated GLBs and source/hash manifest stay in
`build/runtime-characters`. The game loads them from the repository root at
startup. The earlier models remain available when the local conversion is absent.

The [creator's Characters PSX 1.2 listing](https://elbolilloduro.itch.io/characters-psx)
allows use in games and prohibits re-uploading the asset files, including
modified copies. Install the ZIP from that source for a fresh checkout and
keep its FBXs, PNGs, and standalone GLBs in ignored local directories.

The import uses the original authored standing posture and 512×512 UV atlases.
Baked transforms place the feet at the renderer's ground level and orient the
characters forward. The cast uses static poses. The nominally rigged archive
contains a two-frame static pose on checked rigged examples, and some monster
files in that category lack an armature.

| Live Lost enemy | Exact model under `Models/No-Rig/Killer_M/` |
| --- | --- |
| Drifter | `Character_Monster_02.fbx` |
| Stalker | `Character_Monster_05.fbx` |
| Wailer | `Character_Monster.fbx` |
| Brute | `Character_Monster_08.fbx` |

The Lost draw their model from the existing host-supplied archetype. Faction AI
draws from its existing faction and class. Remote players use the class-to-model
mapping until the LAN protocol carries independently selected appearances.
