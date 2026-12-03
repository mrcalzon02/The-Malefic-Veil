package veil;

import java.util.Objects;

/** A bounded host-owned idle or walk phase sent with the matching actor pose. */
public record PlayerMotion(Clip clip, int sample) {
    public enum Clip { IDLE, WALK }

    static final double WALK_METRES = .96;
    static final double HARROWER_WALK_METRES = .68;
    private static final int IDLE_MILLIS = 2000;
    private static final int SAMPLE_COUNT = 256;

    public PlayerMotion {
        Objects.requireNonNull(clip, "clip");
        if (sample < 0 || sample >= SAMPLE_COUNT) throw new IllegalArgumentException("Invalid actor motion sample");
    }

    public double phase() { return sample / (double) SAMPLE_COUNT; }

    static PlayerMotion walk(double metresInCycle) {
        return walk(metresInCycle, WALK_METRES);
    }

    static PlayerMotion walk(double metresInCycle, double cycleMetres) {
        int sample = Math.min(SAMPLE_COUNT - 1, (int) (metresInCycle / cycleMetres * SAMPLE_COUNT));
        return new PlayerMotion(Clip.WALK, sample);
    }

    static PlayerMotion idle(long now, int actorId) {
        int offset = Math.floorMod(now + actorId * 137L, IDLE_MILLIS);
        return new PlayerMotion(Clip.IDLE, offset * SAMPLE_COUNT / IDLE_MILLIS);
    }
}
