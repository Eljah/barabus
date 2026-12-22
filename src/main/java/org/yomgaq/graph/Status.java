package org.yomgaq.graph;

public enum Status {
    CONFIRMED, UNKNOWN, LIMITED, BLOCKED;
    public static Status worst(Status a, Status b) { return a.ordinal() >= b.ordinal() ? a : b; }
    public boolean permits(Profile profile) {
        return switch(profile) {
            case STRICT -> this == CONFIRMED;
            case POTENTIAL -> this == CONFIRMED || this == UNKNOWN;
            case ASSISTED -> this != BLOCKED;
            case WALK -> true;
        };
    }
    public enum Profile { STRICT, POTENTIAL, ASSISTED, WALK }
}
