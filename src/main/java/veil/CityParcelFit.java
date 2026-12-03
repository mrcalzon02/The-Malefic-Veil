package veil;

import java.util.Optional;

/** Paired City A kit fit at the reference shop and freight terminal. */
public record CityParcelFit(boolean widenedSouthDoor) implements CitySceneEdit {
    public static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    public static final HostCitySceneManifest.PlotKey WAREHOUSE =
        new HostCitySceneManifest.PlotKey(18, 4, "2x2_resource_freight-terminal");
    private static final long REFERENCE_SEED = 20261020L;

    /** The shop anchors the receipt. Its result revision covers both exact parcels. */
    @Override public HostCitySceneManifest.PlotKey plot() { return SHOP; }

    public static Optional<CityParcelFit> approved(World baseline, boolean widenedSouthDoor) {
        if (baseline == null || baseline.seed != REFERENCE_SEED
                || baseline.city.version() != CityLayout.Version.FRONTAGE
                || CityOpeningEdit.approved(baseline, SHOP).isEmpty()
                || !HostCitySceneManifest.reviewablePlots(baseline).contains(WAREHOUSE)) {
            return Optional.empty();
        }
        return Optional.of(new CityParcelFit(widenedSouthDoor));
    }

    String recipeRevision(World fitted) {
        if (fitted == null || !equals(fitted.sceneEdit))
            throw new IllegalArgumentException("Reference pair does not match its fitted selection");
        return CityParcelKit.recipeRevision(fitted);
    }
}
