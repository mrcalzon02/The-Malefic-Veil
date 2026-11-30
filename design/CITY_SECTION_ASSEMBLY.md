# City section assembly contract

## Three distinct source roles

Kenney Retro Urban Kit building cubes are whole volumetric sections of a building,
assembled like LEGO bricks. Never stretch them into individual wall strips.
The `wall-a-open` and `wall-b-open` sections deliberately retain open sides and a
cover: use them for covered circulation, awnings and raised building sections.
They are not defective enclosed rooms.

`wall-b-flat`, `wall-b-flat-window` and `wall-b-flat-garage` are actual flat
exterior components. Combine them with custom floors, roofs, partitions and
real apertures. Opaque painted window or garage leaves must not obstruct a
declared usable opening. Glazing stays separately removable and transparent.

## Current candidate dimensions

The source building cube is 1 x 1 x 1. Candidates use one uniform XYZ factor of
3 metres, close to the user's approximate nine-foot tile. Preserve the complete
3 x 3 x 3 section envelope. Do not alter the vehicle scale to force agreement.
Source front is +Y in Blender. Existing faction assets use a different front;
render cameras and snap normals must declare the convention.

Hollow counterparts preserve exterior source UVs and inward wall thickness of
0.12 m. Explicit side interfaces form adjoining rooms; floors and ceilings
remain within each section. Frame positions lie on the nominal 3 m cell faces.
The candidate catalogue records open sides separately from sealed sides.
Only open matching interfaces can establish interior circulation. A snap point
on a sealed side does not imply passage.

Final construction assemblies still require a 5 m or 10 m plot. A 3 m section is
a snap component, not a replacement construction plot. No below-ground geometry
or automatic rescaling is permitted.

## Acceptance and boundaries

Inspect actual GLBs, check bounds and ray-test apertures, thickness, empty room
volume and paired interfaces. Verify exported alpha and usable window openings.
Render exteriors and interiors, including covered sections and a connected
multi-section example. Reimport before reviewing. Preserve rejected studies.

The earlier six-metre study used `wall-type-b`, a low fence. Its rejected
render remains in the gallery. The current assembly uses actual A/B flat walls
and keeps original A/B building and covered sections volumetric.

## Generated city

The one-metre collision grid governs the ground floor. Flat wall bays span three
cells and retain source UV proportions when a span ends midway through a bay.
The 1 m frontage opening has a 2.1 m lintel. At corners and interior partitions,
each solid-to-walkable face gets matching wall geometry.

Closed 3 m roof decks use source roof and concrete textures. Whole A/B cubes sit
on supported upper bays next to open A/B covered terraces. Lot types control the
roof coverage and surface palette. The city uses six-metre parcel cells, and the
layout version and seed allow host and client to rebuild the same ground plan.

Editor candidates provide hollow sections, interchangeable floors and roofs,
partitions, and separately removable glazing. The runtime currently uses the
ground collision plan to realize playable interiors. Usable upper floors,
vertical traversal, and editor glazing in the live renderer require further
game integration.

For the review seed, `KenneyCityAssemblyTest --dump-runtime` exports the exact
city placements and derived triangle surfaces. Run
`tools/render_city_runtime_study.py` in Blender to review the district, street,
and interiors.
