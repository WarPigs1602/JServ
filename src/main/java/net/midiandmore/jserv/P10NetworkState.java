package net.midiandmore.jserv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class P10NetworkState {
    private static final class MutableChannel {
        private final String name;
        private long timestamp;
        private final Set<String> memberNumerics = new HashSet<>();
        private final Map<String, Set<Character>> memberModes = new HashMap<>();
        private final Set<Character> modes = new HashSet<>();
        private final Map<Character, List<String>> modeParameters = new HashMap<>();
        private String topic = "";
        private long topicTimestamp;

        private MutableChannel(String name, long timestamp) {
            this.name = name;
            this.timestamp = timestamp;
        }

        private P10Channel snapshot() {
            return new P10Channel(name, timestamp, memberNumerics, memberModes, modes,
                    modeParameters, topic, topicTimestamp);
        }
    }

    private final Map<String, P10User> usersByNumeric = new LinkedHashMap<>();
    private final Map<String, String> numericsByNick = new HashMap<>();
    private final Map<String, MutableChannel> channelsByName = new LinkedHashMap<>();
    private final Map<String, P10Server> serversByNumeric = new LinkedHashMap<>();
    private final Map<String, String> numericsByServerName = new HashMap<>();

    public synchronized Optional<P10Server> serverByNumeric(String numeric) {
        return Optional.ofNullable(serversByNumeric.get(numeric));
    }

    public synchronized Optional<P10Server> serverByName(String name) {
        String numeric = numericsByServerName.get(key(name));
        return numeric == null ? Optional.empty() : serverByNumeric(numeric);
    }

    public synchronized List<P10Server> servers() {
        return List.copyOf(serversByNumeric.values());
    }

    public synchronized Optional<P10User> userByNumeric(String numeric) {
        return Optional.ofNullable(usersByNumeric.get(numeric));
    }

    public synchronized Optional<P10User> userByNick(String nick) {
        String numeric = numericsByNick.get(key(nick));
        return numeric == null ? Optional.empty() : userByNumeric(numeric);
    }

    public synchronized List<P10User> users() {
        return List.copyOf(usersByNumeric.values());
    }

    public synchronized Optional<P10Channel> channel(String name) {
        MutableChannel channel = channelsByName.get(key(name));
        return channel == null ? Optional.empty() : Optional.of(channel.snapshot());
    }

    public synchronized List<P10Channel> channels() {
        return channelsByName.values().stream().map(MutableChannel::snapshot).toList();
    }

    synchronized P10Event introduceServer(P10Server server) {
        if (serversByNumeric.containsKey(server.numeric())
                || numericsByServerName.containsKey(key(server.name()))) {
            return null;
        }
        serversByNumeric.put(server.numeric(), server);
        numericsByServerName.put(key(server.name()), server.numeric());
        return new P10Event.ServerIntroduced(server);
    }

    synchronized List<P10Event> markServerLinked(String numeric) {
        P10Server previous = serversByNumeric.get(numeric);
        if (previous == null) {
            return List.of();
        }
        List<P10Event> events = new ArrayList<>();
        markLinked(previous, events);
        markPartialChildren(numeric, events);
        return List.copyOf(events);
    }

    synchronized List<P10Event> removeServerTree(String numeric, String reason) {
        Set<String> removedNumerics = new LinkedHashSet<>();
        collectServerTree(numeric, removedNumerics);
        List<P10Event> events = new ArrayList<>();
        List<P10User> affectedUsers = usersByNumeric.values().stream()
                .filter(user -> removedNumerics.contains(user.serverNumeric()))
                .toList();
        for (P10User user : affectedUsers) {
            P10Event event = removeUser(user.numeric(), reason);
            if (event != null) {
                events.add(event);
            }
        }
        for (String serverNumeric : removedNumerics) {
            P10Server server = serversByNumeric.remove(serverNumeric);
            if (server != null) {
                numericsByServerName.remove(key(server.name()));
                events.add(new P10Event.ServerRemoved(server));
            }
        }
        return List.copyOf(events);
    }

    synchronized List<P10Event> introduceUser(P10User user) {
        List<P10Event> events = new ArrayList<>();
        P10User nickCollision = userByNick(user.nick()).orElse(null);
        if (nickCollision != null && !nickCollision.numeric().equals(user.numeric())) {
            events.add(removeUser(nickCollision.numeric(), "nickname collision"));
        }
        P10User previous = usersByNumeric.get(user.numeric());
        if (previous != null) {
            events.add(removeUser(previous.numeric(), "numeric replaced"));
        }
        usersByNumeric.put(user.numeric(), user);
        numericsByNick.put(key(user.nick()), user.numeric());
        events.add(new P10Event.UserIntroduced(user));
        return List.copyOf(events);
    }

    synchronized List<P10Event> renameUser(String numeric, String nick, long timestamp) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null) {
            return List.of();
        }
        List<P10Event> events = new ArrayList<>();
        P10User nickCollision = userByNick(nick).orElse(null);
        if (nickCollision != null && !nickCollision.numeric().equals(numeric)) {
            events.add(removeUser(nickCollision.numeric(), "nickname collision"));
        }
        P10User current = new P10User(previous.numeric(), nick, previous.ident(), previous.host(),
                previous.serverNumeric(), timestamp, previous.modes(), previous.realName(),
                previous.accountName(), previous.accountTimestamp(), previous.accountId(), previous.accountFlags(),
                previous.awayMessage(), previous.setIdent(), previous.setHost(), previous.cloakTargets(),
                previous.ipAddress());
        numericsByNick.remove(key(previous.nick()));
        numericsByNick.put(key(nick), numeric);
        usersByNumeric.put(numeric, current);
        events.add(new P10Event.NickChanged(previous, current));
        return List.copyOf(events);
    }

    synchronized P10Event removeUser(String numeric, String reason) {
        P10User user = usersByNumeric.get(numeric);
        if (user == null) {
            return null;
        }
        List<P10Channel> channels = channelsByName.values().stream()
                .filter(channel -> channel.memberNumerics.contains(numeric))
                .map(MutableChannel::snapshot)
                .toList();
        removeUser(numeric);
        return new P10Event.UserRemoved(user, reason, channels);
    }

    synchronized P10Event createChannel(String userNumeric, String name, long timestamp) {
        P10User creator = usersByNumeric.get(userNumeric);
        if (creator == null) {
            return null;
        }
        MutableChannel channel = channelsByName.get(key(name));
        if (channel == null) {
            channel = new MutableChannel(name, timestamp);
            channelsByName.put(key(name), channel);
        } else if (channel.timestamp == 0 && timestamp != 0) {
            channel.timestamp = timestamp;
        }
        channel.memberNumerics.add(userNumeric);
        channel.memberModes.computeIfAbsent(userNumeric, ignored -> new HashSet<>()).add('o');
        return new P10Event.ChannelCreated(channel.snapshot(), creator);
    }

    synchronized P10Event joinChannel(String userNumeric, String name, long timestamp) {
        return joinChannel(userNumeric, name, timestamp, '\0');
    }

    synchronized P10Event joinChannel(String userNumeric, String name, long timestamp, char memberMode) {
        P10User user = usersByNumeric.get(userNumeric);
        if (user == null) {
            return null;
        }
        if (memberMode != '\0' && !isMemberMode(memberMode)) {
            throw new IllegalArgumentException("Invalid channel member mode");
        }
        MutableChannel channel = channelsByName.get(key(name));
        if (channel == null) {
            channel = new MutableChannel(name, timestamp);
            channelsByName.put(key(name), channel);
        } else if (channel.timestamp == 0 && timestamp != 0) {
            channel.timestamp = timestamp;
        }
        if (!channel.memberNumerics.add(userNumeric)) {
            return null;
        }
        channel.memberModes.remove(userNumeric);
        if (memberMode != '\0') {
            channel.memberModes.computeIfAbsent(userNumeric, ignored -> new HashSet<>()).add(memberMode);
        }
        return new P10Event.UserJoined(user, channel.snapshot());
    }

    synchronized P10Event partChannel(String userNumeric, String name, String reason) {
        P10User user = usersByNumeric.get(userNumeric);
        MutableChannel channel = channelsByName.get(key(name));
        if (user == null || channel == null || !channel.memberNumerics.contains(userNumeric)) {
            return null;
        }
        removeChannelMember(channel, userNumeric);
        P10Channel snapshot = channel.snapshot();
        if (channel.memberNumerics.isEmpty()) {
            channelsByName.remove(key(name));
        }
        return new P10Event.UserParted(user, snapshot, reason);
    }

    synchronized P10Event kickUser(String kickerNumeric, String targetNumeric, String name, String reason) {
        P10User user = usersByNumeric.get(targetNumeric);
        MutableChannel channel = channelsByName.get(key(name));
        if (user == null || channel == null || !channel.memberNumerics.contains(targetNumeric)) {
            return null;
        }
        P10Channel snapshot = channel.snapshot();
        removeChannelMember(channel, targetNumeric);
        if (channel.memberNumerics.isEmpty()) {
            channelsByName.remove(key(name));
        }
        return new P10Event.UserKicked(user, snapshot, kickerNumeric, reason);
    }

    synchronized P10Event changeChannelTopic(
            String sourceNumeric, String name, long channelTimestamp, long topicTimestamp, String topic) {
        MutableChannel channel = channelsByName.get(key(name));
        if (channel == null || (channelTimestamp > 0 && channel.timestamp < channelTimestamp)
                || (topicTimestamp > 0 && channel.topicTimestamp > topicTimestamp)) {
            return null;
        }
        channel.topic = topic;
        channel.topicTimestamp = topic.isEmpty() ? 0 : topicTimestamp;
        return new P10Event.ChannelTopicChanged(channel.snapshot(), sourceNumeric);
    }

    synchronized P10Event changeChannelModes(
            String sourceNumeric, String name, String modeChange, List<String> arguments) {
        MutableChannel channel = channelsByName.get(key(name));
        if (channel == null || modeChange.isEmpty()) {
            return null;
        }
        boolean adding = true;
        int argumentIndex = 0;
        for (char mode : modeChange.toCharArray()) {
            if (mode == '+') {
                adding = true;
            } else if (mode == '-') {
                adding = false;
            } else if (isMemberMode(mode)) {
                if (argumentIndex < arguments.size()) {
                    String target = arguments.get(argumentIndex++);
                    if (channel.memberNumerics.contains(target)) {
                        Set<Character> memberModes = channel.memberModes.computeIfAbsent(
                                target, ignored -> new HashSet<>());
                        if (adding) {
                            memberModes.add(mode);
                        } else {
                            memberModes.remove(mode);
                        }
                        if (memberModes.isEmpty()) {
                            channel.memberModes.remove(target);
                        }
                    }
                }
            } else if (requiresModeArgument(mode, adding)) {
                if (argumentIndex >= arguments.size()) {
                    continue;
                }
                String argument = arguments.get(argumentIndex++);
                if (mode == 'b' || mode == 'e') {
                    List<String> values = channel.modeParameters.computeIfAbsent(mode, ignored -> new ArrayList<>());
                    if (adding) {
                        if (!values.contains(argument)) {
                            values.add(argument);
                        }
                    } else {
                        values.remove(argument);
                        if (values.isEmpty()) {
                            channel.modeParameters.remove(mode);
                        }
                    }
                } else if (adding) {
                    channel.modes.add(mode);
                    channel.modeParameters.put(mode, List.of(argument));
                } else {
                    channel.modes.remove(mode);
                    channel.modeParameters.remove(mode);
                }
            } else if (adding) {
                channel.modes.add(mode);
            } else {
                channel.modes.remove(mode);
            }
        }
        return new P10Event.ChannelModesChanged(channel.snapshot(), sourceNumeric, modeChange, arguments);
    }

    synchronized P10Event clearChannelModes(String sourceNumeric, String name, String modeChange) {
        MutableChannel channel = channelsByName.get(key(name));
        if (channel == null || modeChange.isEmpty()) {
            return null;
        }
        for (char mode : modeChange.toCharArray()) {
            if (isMemberMode(mode)) {
                for (Set<Character> memberModes : channel.memberModes.values()) {
                    memberModes.remove(mode);
                }
                channel.memberModes.values().removeIf(Set::isEmpty);
            } else {
                channel.modes.remove(mode);
                channel.modeParameters.remove(mode);
            }
        }
        return new P10Event.ChannelModesChanged(
                channel.snapshot(), sourceNumeric, "-" + modeChange, List.of());
    }

    synchronized P10Event applyChannelBurst(String sourceNumeric, String name, long timestamp, List<String> burst) {
        MutableChannel channel = channelsByName.get(key(name));
        boolean olderTimestamp = false;
        boolean ignoreModes = false;
        if (channel == null) {
            channel = new MutableChannel(name, timestamp);
            channelsByName.put(key(name), channel);
        } else if (timestamp < channel.timestamp) {
            channel.timestamp = timestamp;
            channel.topic = "";
            channel.topicTimestamp = 0;
            channel.modes.clear();
            channel.modeParameters.clear();
            channel.memberModes.clear();
            olderTimestamp = true;
        } else if (timestamp > channel.timestamp) {
            ignoreModes = true;
        }

        for (int index = 0; index < burst.size(); index++) {
            String item = burst.get(index);
            if (item.startsWith("+")) {
                List<String> arguments = new ArrayList<>();
                for (int modeIndex = 0; modeIndex < item.length(); modeIndex++) {
                    char mode = item.charAt(modeIndex);
                    if (modeIndex > 0 && requiresModeArgument(mode, true) && index + 1 < burst.size()) {
                        arguments.add(burst.get(++index));
                    }
                }
                if (!ignoreModes) {
                    changeChannelModes(sourceNumeric, name, item, arguments);
                }
            } else if (item.startsWith("%")) {
                if (!ignoreModes) {
                    List<String> bans = channel.modeParameters.computeIfAbsent('b', ignored -> new ArrayList<>());
                    for (String ban : item.substring(1).split("[,\\s]+")) {
                        if (!ban.isBlank() && !bans.contains(ban)) {
                            bans.add(ban);
                        }
                    }
                }
            } else {
                addBurstMembers(channel, item, ignoreModes);
            }
        }
        return new P10Event.ChannelBurst(channel.snapshot(), sourceNumeric, olderTimestamp);
    }

    synchronized P10Event changeUserModes(String numeric, String modeChange) {
        return changeUserModes(numeric, modeChange, List.of());
    }

    synchronized P10Event changeUserModes(String numeric, String modeChange, List<String> arguments) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null || modeChange.isEmpty()) {
            return null;
        }
        Set<Character> modes = new HashSet<>(previous.modes());
        boolean adding = true;
        for (char mode : modeChange.toCharArray()) {
            if (mode == '+') {
                adding = true;
            } else if (mode == '-') {
                adding = false;
            } else if (adding) {
                modes.add(mode);
            } else {
                modes.remove(mode);
            }
        }
        String setIdent = previous.setIdent();
        String setHost = previous.setHost();
        if (modeChange.indexOf('h') >= 0) {
            if (modes.contains('h') && !arguments.isEmpty()) {
                String[] hostParts = arguments.get(0).split("@", 2);
                if (hostParts.length == 2) {
                    setIdent = hostParts[0];
                    setHost = hostParts[1];
                } else {
                    setIdent = "";
                    setHost = hostParts[0];
                }
            } else if (!modes.contains('h')) {
                setIdent = "";
                setHost = "";
            }
        }
        P10User current = new P10User(previous.numeric(), previous.nick(), previous.ident(), previous.host(),
                previous.serverNumeric(), previous.signonTimestamp(), modes, previous.realName(),
                previous.accountName(), previous.accountTimestamp(), previous.accountId(), previous.accountFlags(),
                previous.awayMessage(), setIdent, setHost, previous.cloakTargets(), previous.ipAddress());
        if (modeChange.indexOf('r') >= 0 && !modes.contains('r')) {
            current = new P10User(current.numeric(), current.nick(), current.ident(), current.host(),
                    current.serverNumeric(), current.signonTimestamp(), current.modes(), current.realName(),
                    "", 0, 0, 0, current.awayMessage(), current.setIdent(), current.setHost(),
                    current.cloakTargets(), current.ipAddress());
        }
        usersByNumeric.put(numeric, current);
        if (!setIdent.equals(previous.setIdent()) || !setHost.equals(previous.setHost())) {
            return new P10Event.UserHostChanged(previous, current);
        }
        return new P10Event.UserModesChanged(previous, current);
    }

    synchronized P10Event changeUserAccount(
            String numeric, String accountName, long accountTimestamp, long accountId, long accountFlags) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null) {
            return null;
        }
        P10User current = new P10User(previous.numeric(), previous.nick(), previous.ident(), previous.host(),
                previous.serverNumeric(), previous.signonTimestamp(), withMode(previous.modes(), 'r', true),
                previous.realName(),
                accountName, accountTimestamp, accountId, accountFlags, previous.awayMessage(),
                previous.setIdent(), previous.setHost(), previous.cloakTargets(), previous.ipAddress());
        usersByNumeric.put(numeric, current);
        return new P10Event.UserAccountChanged(previous, current);
    }

    synchronized P10Event changeUserAway(String numeric, String awayMessage) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null) {
            return null;
        }
        P10User current = new P10User(previous.numeric(), previous.nick(), previous.ident(), previous.host(),
                previous.serverNumeric(), previous.signonTimestamp(), previous.modes(), previous.realName(),
                previous.accountName(), previous.accountTimestamp(), previous.accountId(), previous.accountFlags(),
                awayMessage, previous.setIdent(), previous.setHost(), previous.cloakTargets(),
                previous.ipAddress());
        usersByNumeric.put(numeric, current);
        return new P10Event.UserAwayChanged(previous, current);
    }

    synchronized P10Event addCloakTarget(String numeric, String targetNumeric) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null || !usersByNumeric.containsKey(targetNumeric)
                || previous.cloakTargets().contains(targetNumeric)) {
            return null;
        }
        Set<String> targets = new HashSet<>(previous.cloakTargets());
        targets.add(targetNumeric);
        P10User current = copyUser(previous, previous.modes(), previous.accountName(),
                previous.accountTimestamp(), previous.accountId(), previous.accountFlags(),
                previous.awayMessage(), previous.setIdent(), previous.setHost(), targets);
        usersByNumeric.put(numeric, current);
        return new P10Event.UserCloaksChanged(previous, current);
    }

    synchronized P10Event clearCloakTargets(String numeric) {
        P10User previous = usersByNumeric.get(numeric);
        if (previous == null || previous.cloakTargets().isEmpty()) {
            return null;
        }
        P10User current = copyUser(previous, previous.modes(), previous.accountName(),
                previous.accountTimestamp(), previous.accountId(), previous.accountFlags(),
                previous.awayMessage(), previous.setIdent(), previous.setHost(), Set.of());
        usersByNumeric.put(numeric, current);
        return new P10Event.UserCloaksChanged(previous, current);
    }

    synchronized List<P10Event> partAllChannels(String numeric, String reason) {
        List<String> channelNames = channelsByName.values().stream()
                .filter(channel -> channel.memberNumerics.contains(numeric))
                .map(channel -> channel.name)
                .toList();
        List<P10Event> events = new ArrayList<>();
        for (String channelName : channelNames) {
            P10Event event = partChannel(numeric, channelName, reason);
            if (event != null) {
                events.add(event);
            }
        }
        return List.copyOf(events);
    }

    synchronized void clear() {
        usersByNumeric.clear();
        numericsByNick.clear();
        channelsByName.clear();
        serversByNumeric.clear();
        numericsByServerName.clear();
    }

    synchronized void reset(P10Server localServer) {
        clear();
        serversByNumeric.put(localServer.numeric(), localServer);
        numericsByServerName.put(key(localServer.name()), localServer.numeric());
    }

    private void collectServerTree(String numeric, Set<String> result) {
        if (!serversByNumeric.containsKey(numeric) || !result.add(numeric)) {
            return;
        }
        for (P10Server server : serversByNumeric.values()) {
            if (numeric.equals(server.parentNumeric())) {
                collectServerTree(server.numeric(), result);
            }
        }
    }

    private void markPartialChildren(String parentNumeric, List<P10Event> events) {
        List<P10Server> children = serversByNumeric.values().stream()
                .filter(server -> parentNumeric.equals(server.parentNumeric())
                        && server.linkState() == P10Server.LinkState.PARTIAL_LINKING)
                .toList();
        for (P10Server child : children) {
            markLinked(child, events);
            markPartialChildren(child.numeric(), events);
        }
    }

    private void markLinked(P10Server previous, List<P10Event> events) {
        if (previous.linkState() == P10Server.LinkState.LINKED) {
            return;
        }
        P10Server current = new P10Server(previous.numeric(), previous.name(), previous.parentNumeric(),
                previous.timestamp(), previous.modes(), previous.description(), P10Server.LinkState.LINKED);
        serversByNumeric.put(current.numeric(), current);
        events.add(new P10Event.ServerLinked(current));
    }

    private P10User removeUser(String numeric) {
        P10User user = usersByNumeric.remove(numeric);
        if (user != null) {
            numericsByNick.remove(key(user.nick()));
            removeFromChannels(numeric);
        }
        return user;
    }

    private void removeFromChannels(String numeric) {
        channelsByName.values().removeIf(channel -> {
            removeChannelMember(channel, numeric);
            return channel.memberNumerics.isEmpty();
        });
    }

    private static void removeChannelMember(MutableChannel channel, String numeric) {
        channel.memberNumerics.remove(numeric);
        channel.memberModes.remove(numeric);
    }

    private static P10User copyUser(
            P10User previous, Set<Character> modes, String accountName, long accountTimestamp,
            long accountId, long accountFlags, String awayMessage, String setIdent, String setHost,
            Set<String> cloakTargets) {
        return new P10User(previous.numeric(), previous.nick(), previous.ident(), previous.host(),
                previous.serverNumeric(), previous.signonTimestamp(), modes, previous.realName(),
                accountName, accountTimestamp, accountId, accountFlags, awayMessage,
                setIdent, setHost, cloakTargets, previous.ipAddress());
    }

    private static Set<Character> withMode(Set<Character> modes, char mode, boolean enabled) {
        Set<Character> updated = new HashSet<>(modes);
        if (enabled) {
            updated.add(mode);
        } else {
            updated.remove(mode);
        }
        return Set.copyOf(updated);
    }

    private static void addBurstMembers(MutableChannel channel, String memberList, boolean ignoreModes) {
        for (String entry : memberList.split(",")) {
            if (entry.length() < 5) {
                continue;
            }
            String numeric = entry.substring(0, 5);
            if (!P10Numeric.isUserNumeric(numeric)) {
                continue;
            }
            channel.memberNumerics.add(numeric);
            int modeStart = entry.indexOf(':', 5);
            if (ignoreModes || modeStart < 0 || modeStart == entry.length() - 1) {
                continue;
            }
            Set<Character> memberModes = channel.memberModes.computeIfAbsent(numeric, ignored -> new HashSet<>());
            for (int modeIndex = modeStart + 1; modeIndex < entry.length(); modeIndex++) {
                char mode = entry.charAt(modeIndex);
                if (isMemberMode(mode)) {
                    memberModes.add(mode);
                }
            }
        }
    }

    private static boolean isMemberMode(char mode) {
        return mode == 'o' || mode == 'v' || mode == 'q' || mode == 'a' || mode == 'h' || mode == 'y';
    }

    private static boolean requiresModeArgument(char mode, boolean adding) {
        return mode == 'b' || mode == 'e' || mode == 'k'
                || (mode == 'j' || mode == 'H' || mode == 'l') && adding;
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
