package io.tracemap.core.model;

public enum Confidence {
    certain(5),
    high(4),
    ambiguous(3),
    partial(2),
    unresolved(1);

    private final int rank;

    Confidence(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public static Confidence parse(String value) {
        if (value == null || value.isBlank()) return unresolved;
        try {
            return Confidence.valueOf(value.toLowerCase());
        } catch (IllegalArgumentException e) {
            return unresolved;
        }
    }
}
