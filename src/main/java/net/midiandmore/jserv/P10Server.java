package net.midiandmore.jserv;

import java.util.Set;

public record P10Server(
        String numeric,
        String name,
        String parentNumeric,
        long timestamp,
        Set<Character> modes,
        String description,
        LinkState linkState) {
    public enum LinkState {
        LINKING,
        PARTIAL_LINKING,
        LINKED
    }

    public P10Server {
        modes = Set.copyOf(modes);
    }
}
