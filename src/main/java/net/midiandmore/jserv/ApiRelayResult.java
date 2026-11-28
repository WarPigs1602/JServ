package net.midiandmore.jserv;

import java.util.List;

record ApiRelayResult(String status, List<String> replies) {
    ApiRelayResult {
        if (status == null || replies == null) {
            throw new IllegalArgumentException("Relay result values must not be null");
        }
        replies = List.copyOf(replies);
    }
}
