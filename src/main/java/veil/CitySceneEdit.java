package veil;

/** Reviewed City A edit carried by the authoritative world recipe. */
public sealed interface CitySceneEdit permits CityFacadeEdit, CityOpeningEdit, CityParcelFit {
    HostCitySceneManifest.PlotKey plot();
}
