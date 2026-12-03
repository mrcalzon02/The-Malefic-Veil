package veil;

/** A Scent of Fear sample carries one compass sector, with no target or range. */
public enum FearScent {
    E, SE, S, SW, W, NW, N, NE;

    static final int SAMPLE_MS = 2000;
    static final int EXPIRES_MS = SAMPLE_MS + 500;
    static final int RANGE = 14;
    static final int SANITY_THRESHOLD = 30;
    private static final FearScent[] DIRECTIONS = values();
    private static final String[] RELATIVE_LABELS = {
        "AHEAD", "AHEAD RIGHT", "RIGHT", "BEHIND RIGHT", "BEHIND", "BEHIND LEFT", "LEFT", "AHEAD LEFT"
    };

    static FearScent direction(double dx, double dy) {
        return DIRECTIONS[octant(Math.atan2(dy, dx))];
    }

    public String relativeLabel(double heading) {
        return RELATIVE_LABELS[Math.floorMod(ordinal() - octant(heading), DIRECTIONS.length)];
    }

    private static int octant(double angle) {
        double wrapped = Math.IEEEremainder(angle, 2 * Math.PI);
        return Math.floorMod(Math.round(wrapped / (Math.PI / 4)), DIRECTIONS.length);
    }
}
