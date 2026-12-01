package veil;

import java.util.List;

/** Source coordinates and attached driver view for the current Kenney truck fleet. */
public record TruckView(int id, double x, double z, double heading, boolean loaded) {
    public static final double SCALE = 1.9;
    // Source cargo is a standalone box. Its length matches the measured
    // rear region [-.3465,.8217]. Lift it to the rear deck and leave the
    // newly visible cargo skin a few millimetres above the stock body.
    public static final double CARGO_NATIVE_CENTER_Z = .2376;
    public static final double CARGO_NATIVE_BASE_Y = .2676;
    public static final double CARGO_SOURCE_SCALE = 1.008;
    public record Eye(double x, double height, double z, double yaw, double pitch) {}

    /** The source points towards -Z, while the simulation heading is measured from +X. */
    private double meshYaw() { return heading + Math.PI / 2; }

    public static TruckView local(Vehicles.State car, Vehicles.Load load) {
        if (car == null || load == null || car.id() != load.carId()) return null;
        boolean loaded = load.resourceType() != null;
        if (!Vehicles.presentationModel(car.id(), loaded).equals(load.model()))
            throw new IllegalStateException("Host returned conflicting truck and cargo models");
        return new TruckView(car.id(), car.x(), car.y(), car.heading(), loaded);
    }

    public static TruckView network(NetLink.Car car, java.util.Map<Integer, String> cargo) {
        return car == null ? null :
            new TruckView(car.id(), car.x(), car.y(), car.heading(), cargo.containsKey(car.id()));
    }

    public static boolean hasDriver(int hitPoints, int driver, int viewer) {
        return hitPoints > 0 && driver >= 0 && driver == viewer;
    }

    public String exterior() { return Vehicles.presentationModel(id, false); }

    public Eye eye(double glance, double pitch) {
        double cs = Math.cos(meshYaw()), sn = Math.sin(meshYaw());
        return new Eye(x + SCALE * (VehicleCabin.EYE_X * cs - VehicleCabin.EYE_Z * sn), VehicleCabin.EYE_HEIGHT * SCALE,
            z + SCALE * (VehicleCabin.EYE_X * sn + VehicleCabin.EYE_Z * cs), heading + glance, pitch);
    }

    public void appendMeshes(List<UrbanScene.ModelInstance> instances) {
        String body = exterior();
        add(instances, body);
        add(instances, VehicleCabin.modelId(body));
        if (loaded) instances.add(cargoInstance());
    }

    public UrbanScene.ModelInstance cargoInstance() {
        if (!loaded) throw new IllegalStateException("An unloaded truck has no rear cargo box");
        return mountedCargo(Vehicles.presentationModel(id, true), x, z, meshYaw(), SCALE, 0);
    }

    /** Mount the standalone Kenney crate on a body, using its exact scene transform. */
    static UrbanScene.ModelInstance mountedCargo(String model,double x,double z,double yaw,
                                                double scale,double groundHeight) {
        double rear = CARGO_NATIVE_CENTER_Z * scale;
        return new UrbanScene.ModelInstance(model,
            x - Math.sin(yaw) * rear, z + Math.cos(yaw) * rear, yaw,
            scale * CARGO_SOURCE_SCALE, 1, groundHeight + scale * CARGO_NATIVE_BASE_Y);
    }

    private void add(List<UrbanScene.ModelInstance> instances, String model) {
        instances.add(new UrbanScene.ModelInstance(model, x, z, meshYaw(), SCALE));
    }
}
