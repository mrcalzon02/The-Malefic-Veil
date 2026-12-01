package veil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Compare actual host truck and cargo states with the assembled local and remote views. */
public final class TruckViewTest {
    private static final double TOL = 1e-9;

    private static void check(boolean ok, String issue) {
        if (!ok) throw new AssertionError(issue);
    }

    private static void until(BooleanSupplier condition, String issue) throws InterruptedException {
        long end = System.nanoTime() + 6_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(18);
        check(condition.getAsBoolean(), issue);
    }

    private static void layers(TruckView view, String body, boolean loaded) throws Exception {
        check(view.exterior().equals(body) && view.loaded() == loaded, "Incorrect truck state mapping");
        var meshes = new ArrayList<UrbanScene.ModelInstance>();
        view.appendMeshes(meshes);
        var expected = new ArrayList<>(List.of(body, VehicleCabin.modelId(body)));
        if (loaded) expected.add(body + "-cargo");
        check(meshes.stream().map(UrbanScene.ModelInstance::model).toList().equals(expected),
            "Loaded model replaced the body/cab instead of adding the bed");
        double cs = Math.cos(view.heading()), sn = Math.sin(view.heading());
        for (int i=0;i<meshes.size();i++) {
            var mesh=meshes.get(i);
            if (i<2) {
                check(mesh.x() == view.x() && mesh.y() == view.z() && mesh.scale() == 1.9,
                    "Cab and chassis use different host transforms");
            } else {
                check(Math.abs((view.x()-mesh.x())*cs+(view.z()-mesh.y())*sn-.45144)<TOL
                    && Math.abs((view.x()-mesh.x())*-sn+(view.z()-mesh.y())*cs)<TOL,
                    "Cargo did not mount behind the driver on the chassis centreline");
                float[] bounds=GlbMesh.asset(body+"-cargo").bounds();
                double frontZ=.2376+bounds[2]*(mesh.scale()/1.9);
                double rearZ=.2376+bounds[5]*(mesh.scale()/1.9);
                check(frontZ>VehicleCabin.EYE_Z+.04 && rearZ<.830
                    && Math.abs(mesh.heightOffset()-.50844)<TOL, "Cargo intrudes into the cab or floats off deck");
            }
            check(Math.abs(Math.sin(mesh.heading()) - cs) < TOL &&
                Math.abs(-Math.cos(mesh.heading()) - sn) < TOL, "Body faces away from travel heading");
        }
        TruckView.Eye head = view.eye(.40,-.2);
        check(Math.abs((head.x() - view.x()) * cs + (head.z() - view.z()) * sn - .7695) < TOL,
            "Cab seat drifted from its forward mounting point");
        check(Math.abs((head.x() - view.x()) * -sn + (head.z() - view.z()) * cs + .342) < TOL,
            "Cab eye is no longer over the driver's side");
        check(Math.abs(head.height() - 1.33) < TOL && head.yaw() == view.heading() + .40
            && head.pitch() == -.2, "Cab eye lost independent look");
        check(GlbMesh.asset(body).surfaces().stream().anyMatch(s -> s.alphaMode() == GlbMesh.AlphaMode.BLEND
            && s.opacity() > 0 && s.opacity() < 1), "Rendered body is missing translucent glazing");
        check(VehicleCabin.mesh(body).triangleCount() > 100, "No attached cab geometry");
    }

    public static void main(String[] args) throws Exception {
        var world = new World(20261020L, CityLayout.Version.FRONTAGE);
        var fleet = new Vehicles(world);
        for (int id = 0; id < 2; id++) {
            var state = fleet.state(id);
            String body = id == 0 ? "truck-green" : "truck-grey";
            String item = id == 0 ? "METAL_STOCK" : "MACHINE_PARTS";
            layers(TruckView.local(state,fleet.cargo(id)),body,false);
            check(fleet.loadCargo(id,item),"Host refused the correct parked vehicle load");
            var ready = TruckView.local(fleet.state(id),fleet.cargo(id));
            layers(ready,body,true);
            check(fleet.enter(1,state.x(),state.y(),id)
                && TruckView.hasDriver(state.hp(),fleet.state(id).driverId(),1),"Loaded truck is undrivable");
            check(!TruckView.hasDriver(state.hp(),fleet.state(id).driverId(),2),
                "Another driver received the first-person cab");
            check(fleet.input(1,1,0),"Loaded truck does not accept steering input");
            fleet.advance(50);
            check(fleet.carDrivenBy(1)==id && fleet.state(id).speed()<=3.2,"Loaded handling/driver ID changed");
            check(fleet.input(1,0,0),"Lost driver while braking");
            fleet.advance(1000);
            fleet.advance(1000);
            check(fleet.exit(1)!=null && item.equals(fleet.takeCargo(id)),"Loaded truck did not unload");
            layers(TruckView.local(fleet.state(id),fleet.cargo(id)),body,false);
            check(fleet.restore(id,state.x(),state.y(),state.heading(),state.fuel(),state.hp())
                && fleet.restoreCargo(id,item),"Durable truck model could not enter restored cargo state");
            check(fleet.state(id).driverId()<0,"Restore incorrectly opened first-person cab");
            layers(TruckView.local(fleet.state(id),fleet.cargo(id)),body,true);
            check(item.equals(fleet.takeCargo(id)) && fleet.enter(1,state.x(),state.y(),id),
                "Unloaded truck is undrivable");
            check(fleet.exit(1)!=null,"Failed to leave unloaded cab");
        }
        try (var server = new LanServer(0,42);
             var driver = new NetLink("127.0.0.1",server.port());
             var observer = new NetLink("localhost",server.port())) {
            until(()->driver.cars.size()>=2&&observer.cars.size()>=2,"Fleet snapshots missing");
            for (int iter = 0; iter < 2; iter++) {
                final int id = iter;
                String body=id==0?"truck-green":"truck-grey";
                String item=id==0?"METAL_STOCK":"MACHINE_PARTS";
                check(server.match.vehicles.loadCargo(id,item),"Host rejected LAN cargo setup");
                until(()->item.equals(driver.truckCargo.get(id))&&item.equals(observer.truckCargo.get(id)),
                    "Host cargo state did not reach both clients");
                layers(TruckView.network(driver.cars.get(id),driver.truckCargo),body,true);
                layers(TruckView.network(observer.cars.get(id),observer.truckCargo),body,true);
                var actual=server.match.vehicles.state(id);
                var player=server.match.player(driver.id);
                player.x=actual.x();player.y=actual.y();
                driver.ride(id);
                until(()->driver.drivenCar()==id&&observer.cars.get(id).driverId()==driver.id,
                    "LAN authority did not grant and replicate the correct seat");
                var seen=observer.cars.get(id);
                check(TruckView.hasDriver(seen.hp(),seen.driverId(),driver.id)
                    && !TruckView.hasDriver(seen.hp(),seen.driverId(),observer.id),
                    "LAN spectator entered the other player's first-person cab");
                driver.exitCar();
                until(()->driver.drivenCar()<0&&observer.cars.get(id).driverId()<0,"LAN did not exit cab");
                check(item.equals(server.match.vehicles.takeCargo(id)),"Host rejected LAN unload setup");
                until(()->!driver.truckCargo.containsKey(id)&&!observer.truckCargo.containsKey(id),
                    "Host did not publish removal of the bed overlay");
                layers(TruckView.network(driver.cars.get(id),driver.truckCargo),body,false);
            }
        }
        System.out.println("PASS TruckViewTest: both bodies/load states, seats, glass, restore and two-client cargo parity");
    }
}
