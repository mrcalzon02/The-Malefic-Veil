# City kit inventory and interactions

City A has three layout layers. The 6 m parcel grid orders streets and lots.
The 3 m assembly grid orders city sections, rooms and exterior pieces. The
5 m and 10 m construction plots govern authored assembly envelope checks.

## Search and reuse

In the game editor, open **Source Models** and search by name, source, role or availability. Select a result to see its runtime status, review evidence and source provenance. **Placeable** enables Place. **In game** identifies models bound to existing gameplay uses. **Staged** and **Source only** entries expose the inventory for review. The full portable build lists 349 entries, including 186 placeable models.

`python tools/index_city_assets.py --find "lamp"` searches the reusable catalog.
Use `--find "fuel-pump" --details` for source hash, local dimensions, mount,
proposed parts cost, resource pool and drop rows. The same search supports
roof, floor, awning, bench, bin, signage, planting and clutter terms.

`data/city-asset-index.json` includes the licensed Kenney pack, manifest-verified
Beckenburg models and the original city kit parts. Each published Beckenburg
file was checked against the hash in its exact release manifest. The local
Beckenburg source index contains the full project inventory and separates
published CC0 models from other project assets requiring individual review.
Use the tool's `--all-beckenburg` search flag after providing a full source
snapshot during generation. Asset source axes and build axes appear in each row.

Civic brick and workshop steel share snap interfaces. Both provide a floor,
roof, flat wall, door wall, window wall, partition and corner return. The
short return meets adjoining wall thickness. Editor demonstrations verify
route clearance, support, plot containment and roof and floor joints. Eight
Beckenburg furnishings are staged at source scale with provenance in
`data/city-associated-furnishings.json`.

Street dressing combines Kenney lamps, benches, shrubs, trees and larger
waste bins with original pumps, canopy, diner sign, awning, park bin, ads and
litter. `data/city-street-source-parts.json` holds recommended source models,
scales and mounts. The street demonstration pairs a two-bay diner with a
covered fuel stop and keeps the door and pump approaches open.

## Fitted City A parcels

Open a named Frontage world with seed 20261020 and save its editor geometry. In **City Reviews**, choose **Export fitted shop and freight terminal**, then select the exported ZIP with **Activate reviewed edit**. Restart the host to load both kits. The selection uses the shop at (6, 18) and the terminal at (18, 4). It carries the current shop doorway width and preserves the established stairs, room lights, upstairs pickups and freight yard. **Restore seeded City A** returns the buildings to the generated layout on next start. A wider opening with a parked truck must be cleared before resealing.

## Seeded room furnishings

Shops, pharmacies and markets use pantry units, shelves and tables. Workshops, supply depots and freight terminals use benches, cabinets, equipment, and pallets. The renderer places the exact source-backed meshes at the floor elevation on each storey. The layout reserves paths through doorways and stairs and keeps upstairs pickups and loading approaches clear. The furniture is visual dressing in this build. The Source Models palette also allows individual placement in editor overlays. [Source provenance](../assets/game/beckenburg/PROVENANCE.txt)

## Function and construction

The searchable catalog records proposed actions, weighted resource pools,
drop quantities, build materials and attachment families. Item references are
checked against `economy/items.csv`. Asset search is currently an authoring
tool. The live host owns searchable world salvage and credits the player's
inventory through its existing authoritative interaction path. Asset pool
proposals remain separate from the host's currently active profiles.

City map placements remain world-owned. The staged modules can be composed in
editor assemblies with typed anchors and measured openings.
`tools/check_city_build_plan.py` checks part hashes, plot bounds and
proposed material totals for an exported assembly recipe. Pass an inventory
file to test its proposed material budget before build integration. Player recipes,
placement transactions and collision for these new modules still need a host
build path and GLB integration. Active fueling, seating and restaurant
interactions each need their own gameplay binding.


## Street wear and burned vehicles

Use the `dirt`, `gravel`, `rubble`, `trash`, `leaves` and `oil-tire`
ground overlays as horizontal visuals. Each staged GLB lifts its surface 12 mm
to avoid fighting the base road mesh. Ground overlays supply no collision or
inventory. Their transparent edges require an alpha-aware runtime pass.

The three garbage-bag models have measured floor contact. The torn version
has an actual opening with separate visible wrappers. Bag search and wreck
salvage profiles are proposed. Wreck rows identify the exact source vehicle
and its baked urban-dressing scale. Place the wreck export at 1.0 to preserve
that size.

The game renderer currently adds existing Kenney rubble and wood to new
frontage layouts. Its seeded plan also returns proposed decal and bag slots
that avoid door approaches and host collision. Use the placement export from
`KenneyCityAssemblyTest --dump-runtime` to inspect the plan.
