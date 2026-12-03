package veil;

import java.util.StringJoiner;

/** Listening Horror cues are snapshots of occupied direction sectors. */
final class ListeningHorror {
    static final int RANGE = 9;
    static final int ACTIVE_MS = 5000;
    static final int PULSE_MS = 1500;
    static final int COOLDOWN_MS = 26000;
    static final int MAX_MASK = 255;
    private static final FearScent[] DIRECTIONS = FearScent.values();
    private static final String[] SHORT_LABELS = {"A", "AR", "R", "BR", "B", "BL", "L", "AL"};

    enum Status { OK, ROLE_REQUIRED, NOT_READY, COOLDOWN }
    record Result(Status status, long activeMs, long cooldownMs) {}
    record Pulse(long sequence, int directions) {}

    private ListeningHorror() {}

    static String movementLabel(int mask, double heading) {
        if (mask == 0) return "";
        if (Integer.bitCount(mask) == 1) {
            return "MOVEMENT  " + DIRECTIONS[Integer.numberOfTrailingZeros(mask)].relativeLabel(heading);
        }
        int facing = FearScent.direction(Math.cos(heading), Math.sin(heading)).ordinal();
        var directions = new StringJoiner("/");
        for (int i = 0; i < DIRECTIONS.length; i++) {
            if ((mask & (1 << ((facing + i) % DIRECTIONS.length))) != 0) directions.add(SHORT_LABELS[i]);
        }
        return "MOVEMENT  " + directions;
    }
}
