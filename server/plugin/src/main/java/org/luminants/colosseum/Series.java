package org.luminants.colosseum;

final class Series {
    private final int target;
    private final int[] rounds = new int[2], hits = new int[2];
    private boolean closed;
    Series(int bestOf) {
        if (bestOf < 1 || bestOf > 5 || bestOf % 2 == 0) throw new IllegalArgumentException("bestOf");
        target = bestOf / 2 + 1;
    }
    boolean hit(int side) { if (closed) return false; return ++hits[side] == 100; }
    boolean round(int side) { if (closed) throw new IllegalStateException("closed"); hits[0]=hits[1]=0; return closed = ++rounds[side] >= target; }
    int score(int side) { return rounds[side]; }
    int hits(int side) { return hits[side]; }
}
