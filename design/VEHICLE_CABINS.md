# Kenney vehicle cabs, cargo and glass

The game currently drives the green and grey Kenney trucks. Their mounted
interior uses the stock model scale of 1.9. The driver pose, original body,
cab furniture and glass all share the same vehicle origin and rotation.
Driver view adds independent glances to the vehicle's authoritative heading.

`Vehicles` exposes the correct color and loaded model designation. A loaded
truck adds the original stock cargo mesh mounted at the back of its own bed.
The source cargo model is centered at its own origin. Its measured mount is
native Z +0.2376, Y +0.2676, with a 1.008 scale multiplier to keep the visible
rear panels clear of the underlying shell. The cab, windshield and driver-seat
attachment are the same for either load. Host cargo, movement and persistence
retain their existing authority.

`VehicleGlazing` checks the verified stock model hash and separates the
windshield and side panes from the painted atlas regions. The window pass
depth-tests the tinted glass after the world and leaves depth unwritten. The
two stock foliage atlases instead use a cutoff so transparent texels leave
the background clear and covered leaf pixels retain depth.

`VehicleCabinGeometryTest --dump` exports the exact cab, body, pane and cargo
geometry for `tools/build_vehicle_cabin_study.py`. The Blender GLBs are staged
review assets. The actual game uses the fitted `VehicleCabin` geometry and the
original stock body source. The GGBot cars remain parked city scenery.

`TruckViewTest` exercises both colors in loaded and unloaded states, actual
driving and unloading, restore, and two-client cargo replication. Additional
OpenGL driver views are stored under `previews/city-sections/vehicle-cabins/live`.
