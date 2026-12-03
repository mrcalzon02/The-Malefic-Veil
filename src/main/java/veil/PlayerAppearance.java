package veil;

import java.util.List;
import java.util.Objects;

/** Canonical human actor identity derived from the host's roster and equipped class. */
public record PlayerAppearance(CharacterRoster.Faction faction, int classId, String roleId, String appearanceId) {
    private static final List<String> LEGACY_CLASSES = List.of(
        "unraveled-warden", "unraveled-stitcher", "unraveled-hollow", "penitent-confessor");
    private static final String UNASSIGNED = "-";

    public PlayerAppearance {
        FactionClasses.Role role = roleFor(faction, classId, isHarrower(roleId) ? roleId : null);
        if (!Objects.equals(roleId, roleId(role)) || !Objects.equals(appearanceId, appearanceId(faction, role)))
            throw new IllegalArgumentException("Actor appearance does not match its host faction and class");
    }

    /** Null faction carries an unenrolled player's actual equipped class. */
    public static PlayerAppearance resolve(CharacterRoster.Faction faction, int classId) {
        return resolve(faction, classId, null);
    }

    /** The selected typed role is separate from the compatibility class number. */
    public static PlayerAppearance resolve(CharacterRoster.Faction faction, int classId, String selectedRoleId) {
        var role = roleFor(faction, classId, selectedRoleId);
        return new PlayerAppearance(faction, classId, roleId(role), appearanceId(faction, role));
    }

    public static PlayerAppearance read(String factionId, int classId, String roleId, String appearanceId) {
        return read(factionId, classId, roleId, appearanceId, false);
    }

    static PlayerAppearance read(String factionId, int classId, String roleId, String appearanceId,
                                 boolean typedRoles) {
        if (!typedRoles && isHarrower(roleId))
            throw new IllegalArgumentException("Typed actor role was not negotiated");
        CharacterRoster.Faction faction = UNASSIGNED.equals(factionId)
            ? null : CharacterRoster.Faction.valueOf(factionId);
        return new PlayerAppearance(faction, classId, roleId, appearanceId);
    }

    public String factionId() { return faction == null ? UNASSIGNED : faction.name(); }

    /** Bound authored models and the two temporary packaged faction stand-ins. */
    public String meshId() {
        var appearance = CharacterRoster.get(appearanceId);
        if (appearance.runtimeReady()) return appearance.meshId();
        return switch (appearanceId) {
            case "penitent-confessor" -> "hero-occultist";
            case "begotten-harrower" -> "hero-begotten-harrower";
            default -> throw new IllegalStateException("Missing packaged appearance " + appearanceId);
        };
    }

    static boolean isHarrower(String roleId) { return FactionClasses.HARROWER_ID.equals(roleId); }

    private static FactionClasses.Role roleFor(CharacterRoster.Faction faction, int classId, String selectedRoleId) {
        if (classId < 0 || classId >= LEGACY_CLASSES.size()) throw new IllegalArgumentException("Unknown actor class");
        if (selectedRoleId != null) {
            if (faction != CharacterRoster.Faction.THE_BEGOTTEN || !isHarrower(selectedRoleId))
                throw new IllegalArgumentException("Typed actor role does not match its host faction");
            return FactionClasses.get(selectedRoleId);
        }
        var role = FactionClasses.get(LEGACY_CLASSES.get(classId));
        return faction == null || role.faction() == faction ? role : null;
    }

    private static String roleId(FactionClasses.Role role) {
        return role == null ? UNASSIGNED : role.id();
    }

    private static String appearanceId(CharacterRoster.Faction faction, FactionClasses.Role role) {
        if (role == null) {
            return switch (faction) {
                case THE_UNRAVELED -> "unraveled-warden";
                case THE_PENITENT -> "penitent-confessor";
                case THE_BEGOTTEN -> "begotten-harrower";
            };
        }
        return switch (role.id()) {
            case "unraveled-stitcher" -> "unraveled-medic";
            case "unraveled-hollow" -> "unraveled-shade";
            default -> role.id();
        };
    }
}
