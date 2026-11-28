package net.midiandmore.jserv;

public interface P10Service extends AutoCloseable {
    void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message);

    default void onNetworkEvent(ServiceContext context, P10Event event) {
    }

    default void onTimer(ServiceContext context) {
    }

    /** Channels this service joins as part of the local link burst. */
    default java.util.List<String> burstChannels() {
        return java.util.List.of();
    }

    /** Status mode ('o' for op) the service takes in its burst channels; '\0' for none. */
    default char burstChannelMode() {
        return '\0';
    }

    /** Saved topic to restore after the uplink burst; blank for none. */
    default String savedChannelTopic(String channel) {
        return "";
    }

    /** Service-specific functions callable through the management API (when allowlisted in the config). */
    default java.util.List<ApiFunction> apiFunctions() {
        return java.util.List.of();
    }

    @Override
    default void close() {
    }
}
