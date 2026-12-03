package veil;

import java.io.IOException;
import java.util.Base64;

/** Bounded selected-city preface, before the server creates a player or sends WELCOME. */
final class CitySceneWire {
    private static final String PREFIX = "CITY_SCENE|1|";
    private static final int MAX_PAYLOAD = (HostCitySceneSelection.MAX_BYTES * 4 + 2) / 3;
    static final int MAX_FRAME = MAX_PAYLOAD + 160;
    static final int ACK_LIMIT = 90;
    static final int ACK_TIMEOUT_MS = 8000;

    private CitySceneWire() {}

    static boolean isOffer(String frame) {
        return frame != null && frame.startsWith("CITY_SCENE|");
    }

    static String offer(HostCitySceneSelection scene) {
        var manifest = scene.manifest();
        return PREFIX + manifest.worldId() + "|" + manifest.seed() + "|" + manifest.layout().id()
            + "|" + scene.revision() + "|" + Base64.getUrlEncoder().withoutPadding().encodeToString(scene.encode());
    }

    static HostCitySceneSelection read(String frame) throws IOException {
        if (frame == null || frame.length() > MAX_FRAME || !frame.startsWith(PREFIX))
            throw new IOException("Invalid selected-city scene offer");
        String[] fields = frame.split("\\|", -1);
        if (fields.length != 7 || fields[6].length() > MAX_PAYLOAD)
            throw new IOException("Invalid selected-city scene offer");
        try {
            HostCitySceneSelection scene = HostCitySceneSelection.read(Base64.getUrlDecoder().decode(fields[6]));
            if (!offer(scene).equals(frame))
                throw new IOException("Selected-city scene offer identity or revision mismatch");
            return scene;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid selected-city scene payload", invalid);
        }
    }

    static String ack(String revision) { return "CITY_SCENE_ACK|1|" + revision; }

    static String ready(String revision) { return "SCENE_READY|" + revision; }
}
