# City vehicle wreck review

The staged wreck set uses four exact Malefic Veil source models. GGBotNet's
stock green wagon and blue saloon remain distinct from the pack's existing
stock 06 wreck. Kenney's actual green and grey full truck models supply the
other pair. Their corresponding cargo-named meshes are separate cargo boxes.
The city authoring pipeline uses each accepted CC0 ZIP by checksum. Original
mesh and atlas checksums are recorded per candidate.

| Export | Damage focus | Triangles |
|---|---|---:|
| city-wreck-ggbot-01-car-burnt | Hood and leading roof soot, repaired tailgate cut, exposed seat frames | 1474 |
| city-wreck-ggbot-02-car2-burnt | Roof and rear-quarter burn, surviving blue bodywork, open cabin and hatch | 1248 |
| city-wreck-kenney-truck-green-burnt | Cab fire and rising roof soot, intact painted green cargo bay | 676 |
| city-wreck-kenney-truck-grey-burnt | Rear and side heat rings, recognizably grey front cab | 676 |

Each candidate has reimported front, back, closeup and neutral clay test
renders under `previews/city-sections/vehicle-wrecks`. Comparison with the
intact Kenney truck confirmed original wheel and bumper textures, cargo
markings and panel orientation. The GGBot body variants retain their original
recognizable grilles, lamp positions, paint and roof proportions. Actual
open front windows expose dark interiors, and rusted pillars support the
GGBot roof lines. The Kenney side windows and wheels still use the original
painted forms.

Earlier glazing and atlas channel studies are retained under
`previews/city-sections/retained-attempts`. Those studies showed wooden-looking
support gaps or painted landmark distortion. Final exports corrected the
rear wagon and source UV transfer. The carrier model is stationary.

The independent GLB checks measured 100% UV coverage, 100% image coverage,
embedded 1024×1024 albedo and roughness, all 12 open windshield sample lanes,
and exact original bounds at the versioned street-dressing scale. Static
GGBot uses 0.52× and static Kenney uses 1.05×. Export placement uses scale
1.0 because those factors are already baked in. Ground offsets are explicit.
See `city-vehicle-wreck-inspection.json` and
`city-vehicle-wreck-gate.json`. Gate state is four visual review holds with
zero technical rejects. All assets stay staged under
`build/candidates/city-vehicle-wrecks`.

To regenerate, run Blender 5.0 in background mode using
`tools/build_city_vehicle_wrecks.py`. The script reads the exact project
Kenney archive and checks the shipped GGBot archive using the Java runtime's
pinned SHA-256. Use `--ggbot-archive` after the Blender argument separator
to select a verified copy elsewhere. The editable master retains original
panel UVs and procedural source materials. The baked GLB uses a single
runtime UV channel alongside its ground snap socket.
