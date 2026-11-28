package net.midiandmore.jserv;

import java.util.Map;
import java.util.Set;
import java.util.List;

public record P10Channel(
        String name,
        long timestamp,
        Set<String> memberNumerics,
        Map<String, Set<Character>> memberModes,
        Set<Character> modes,
        Map<Character, List<String>> modeParameters,
        String topic,
        long topicTimestamp) {
    public P10Channel {
        memberNumerics = Set.copyOf(memberNumerics);
        memberModes = memberModes.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(
                        Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
        modes = Set.copyOf(modes);
        modeParameters = modeParameters.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(
                        Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }

    public P10Channel(String name, long timestamp, Set<String> memberNumerics) {
        this(name, timestamp, memberNumerics, Map.of(), Set.of(), Map.of(), "", 0);
    }
}
