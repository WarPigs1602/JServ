package net.midiandmore.jserv;

import java.util.List;

public sealed interface P10Event {
    record ServerIntroduced(P10Server server) implements P10Event {
    }

    record ServerRemoved(P10Server server) implements P10Event {
    }

    record ServerLinked(P10Server server) implements P10Event {
    }

    record UserIntroduced(P10User user) implements P10Event {
    }

    record NickChanged(P10User previous, P10User current) implements P10Event {
    }

    record UserRemoved(P10User user, String reason, List<P10Channel> channels) implements P10Event {
        public UserRemoved {
            channels = List.copyOf(channels);
        }
    }

    record ChannelCreated(P10Channel channel, P10User creator) implements P10Event {
    }

    record ChannelBurst(P10Channel channel, String sourceNumeric, boolean olderTimestamp) implements P10Event {
    }

    record ChannelTopicChanged(P10Channel channel, String sourceNumeric) implements P10Event {
    }

    record ChannelModesChanged(
            P10Channel channel, String sourceNumeric, String modeChange, List<String> arguments)
            implements P10Event {
        public ChannelModesChanged {
            arguments = List.copyOf(arguments);
        }
    }

    record MessageReceived(
            String sourceNumeric, String sourceNick, String target, String message, boolean notice)
            implements P10Event {
    }

    record UserJoined(P10User user, P10Channel channel) implements P10Event {
    }

    record UserParted(P10User user, P10Channel channel, String reason) implements P10Event {
    }

    record UserKicked(P10User user, P10Channel channel, String kickerNumeric, String reason) implements P10Event {
    }

    record UserModesChanged(P10User previous, P10User current) implements P10Event {
    }

    record UserAccountChanged(P10User previous, P10User current) implements P10Event {
    }

    record UserAwayChanged(P10User previous, P10User current) implements P10Event {
    }

    record UserHostChanged(P10User previous, P10User current) implements P10Event {
    }

    record UserCloaksChanged(P10User previous, P10User current) implements P10Event {
    }

    record ServerJupeReceived(
            String server, String reason, long durationSeconds, long lastModified, boolean active)
            implements P10Event {
    }

    record UnhandledCommand(String prefix, String command, List<String> parameters) implements P10Event {
        public UnhandledCommand {
            parameters = List.copyOf(parameters);
        }
    }
}
