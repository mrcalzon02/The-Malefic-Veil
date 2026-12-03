# Unraveled Warden · 3 December 2026

**Status** · Technical candidate. Keep staged for art and live-game review.

The Warden carries a blue heater casing over a navy work jacket, an ochre road-sign shoulder guard, a smaller pressed plate on the other arm, and a repaired canvas carrier. The straps run from the front over the shoulders onto the carrier. The radio, lens, respirator, gloves, knee plates and patched boots each use their own regions of an original packed atlas. The authoring scene contains no imported geometry, textures or animation.

| Check | Finding |
| --- | --- |
| Export | `unraveled-warden.glb`, 988,452 bytes. 4,032 triangles, 31 nodes, 15 rigid mesh parts, zero degenerate triangles and zero skins. |
| Orientation and size | glTF +Y up, −Z forward, origin between the feet. Idle sample reaches 1.814 m above ground level at 0.659 m wide. Widest measured pose 0.667 m. |
| Surfaces | One embedded 1024×1024 PNG, image-bearing nondegenerate UVs over 100% of triangle area. Editable Blender source reopened with its packed 1024×1024 atlas and readable pixels. |
| Motion | `idle` 2.00 seconds and `walk` 0.90 seconds, each with 13 animated channels. The root is stationary. The walk covers a 0.96 m gait in place, with opposite arm and leg swing, lifting swing foot and fixed contact floor. Across 17 reimported samples per clip, the lowest vertex was within 2.55 mm of the ground. |
| Inspection | Viewed the actual reimported front, rear, detail, clay, walk-contact and walk-swing images. The close view shows separate painted plate, woven webbing, stitched pouches and rubber soles. The walk views show clear knee and boot articulation without large openings at the joints. |
| Independent runtime check | Java 17 read the exact candidate and generated 21 poses of 4,032 triangles each. Bind bounds were 2.0 mm above ground at the soles and 1.795 m above the ground at the top. The parallel native pilot drew both idle and walk for two authenticated seats. |

## Review criteria

| Criterion | Score / 5 | Evidence |
| --- | ---: | --- |
| Silhouette and scale | 4 | Human scale is close to the local cast, with a clear asymmetrical shoulder profile and recognizable visor and backpack. |
| Material coherence | 4 | The ochre roadside plate, painted blue steel, denim and carrier canvas read as separate materials. Bolts and paint wear sit on the repaired panels. |
| Joint and attachment finish | 3 | Cuff overlaps cover the gross articulation gaps. Faceted cloth transitions at the neck and elbows remain pronounced and the lower forward harness termination still needs close review. |
| Comparison to local cast | 3 | The dark workwear and restrained detail fit the local PSX references. The rigid segmentation is visibly more pronounced, especially in the elbows, gaiters and rear of the pelvis. |
| Faction identity | 4 | Mismatched salvage armor, repair hardware and practical equipment fit the Unraveled. |

The local comparison was the existing private character quarter view, SHA-256 `698b16d5cf88b423004f806917891943afe209aa02214d7ae543b0ab738dbfa8`. Nothing from that reference went into the candidate or these previews. Exact final render hashes and all sampled bounds are recorded in `inspection.json`, tied to GLB SHA-256 `38f8965c19cbe3dad872a71b88013d348d49310a68193da2f4aff31f16a0693c`.

The first export is retained in `attempt-1/` after it exceeded the rigid part and triangle budgets. `attempt-2/` retains the runtime-budget revision and the six renders that exposed same-side arm/leg swing, flatter harness routing, and visible calf seams. Revision three corrects the gait, routes the harness over the shoulders, and adds overlap at elbows, knees and boots.

The independent native captures are under `urban-scene-manifest/warden-gl-pilot/evidence-v3/` in the session's visual evidence folder. At the fixed City A camera the visor, asymmetrical shoulder, chest repair and knee pads remain readable against brick. The coat and lower legs render darker than in the neutral studio. The walk silhouettes change distinctly as the actor approaches.

The candidate is a two-clip locomotion pilot. It still needs art acceptance and gameplay-context checking of foot contact and cadence on level ground and stairs, plus the later combat, equipment and downed states.

Java2D rendered the same host-approved walk sample as OpenGL. At the fixed camera, removing only the atlas changed 19,268 pixels in the Warden region. The actor remains translucent at the host's 61% opacity, and the City A foreground is framed more tightly in Java2D.

## Run the staged asset

From the repository root, start the normal Java 17 GPU client with the JVM property
`-Dveil.preview.warden=true` before the JAR argument. Connect a second account
equipped with Warden and observe it in the world. The reviewed preview GLB is
available in this directory. The normal release asset lock omits this candidate.

[Archived studio and native previews](../../../docs/asset-gallery/actor-warden.md)
