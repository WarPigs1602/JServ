package net.midiandmore.jserv;

import java.util.List;
import java.util.OptionalLong;

public interface ServiceContext {
    String serviceNick();

    default String serviceNumeric() {
        return "";
    }

    P10NetworkState networkState();

    void reply(String sourceNumeric, String message);

    default void notice(String sourceNumeric, String message) {
        reply(sourceNumeric, message);
    }

    /** Two-character numeric of the local server; needed for server-originated commands. */
    default String serverNumeric() {
        return "";
    }

    /** Sends one complete P10 line (including the source prefix) to the uplink. */
    default void sendRaw(String line) {
        throw new UnsupportedOperationException("Raw P10 output is not supported");
    }

    /**
     * Makes another service of this JServ instance join a channel (and optionally op it); all
     * services see the join as a normal network event. Returns false if no such local service exists.
     */
    /** Nick of the first local service of the given type, or an empty string. */
    default String localServiceNick(String type) {
        return "";
    }

    default boolean joinLocalService(String serviceNick, String channel, boolean op) {
        return false;
    }

    /** Disconnects a user network-wide (P10 KILL) and updates the local network state. */
    default void killUser(String targetNumeric, String reason) {
        throw new UnsupportedOperationException("Killing users is not supported");
    }

    /** Kicks a user from a channel as this service and updates the local network state. */
    default void kickUser(String channel, String targetNumeric, String reason) {
        throw new UnsupportedOperationException("Kicking users is not supported");
    }

    /**
     * Introduces an additional local user (fake or patrol client) and returns its numeric.
     * Throws IllegalStateException while the link is not synchronized yet.
     */
    default String introduceUser(String nick, String ident, String host, String ipAddress, String realName,
            String modes) {
        throw new UnsupportedOperationException("Introducing users is not supported");
    }

    /** Makes a local user introduced through {@link #introduceUser} join a channel. */
    default void joinChannelAs(String userNumeric, String channel) {
        throw new UnsupportedOperationException("Joining channels as another user is not supported");
    }

    /** Disconnects a local user introduced through {@link #introduceUser}. */
    default void quitUser(String userNumeric, String reason) {
        throw new UnsupportedOperationException("Quitting users is not supported");
    }

    /** Makes a local user introduced through {@link #introduceUser} leave a channel. */
    default void partChannelAs(String userNumeric, String channel, String reason) {
        throw new UnsupportedOperationException("Leaving channels as another user is not supported");
    }

    /** Sends a notice from a local user introduced through {@link #introduceUser} to another user. */
    default void noticeAs(String sourceNumeric, String targetNumeric, String message) {
        throw new UnsupportedOperationException("Sending notices as another user is not supported");
    }

    default void joinChannel(String channel) {
        throw new UnsupportedOperationException("Joining channels is not supported");
    }

    default void partChannel(String channel, String reason) {
        throw new UnsupportedOperationException("Leaving channels is not supported");
    }

    default void setUserAccount(String targetNumeric, String accountName, long accountTimestamp) {
        setUserAccount(targetNumeric, accountName, accountTimestamp, 0);
    }

    default void setUserAccount(String targetNumeric, String accountName, long accountTimestamp, long accountId) {
        throw new UnsupportedOperationException("Setting network account state is not supported");
    }

    default void setChannelModes(String channel, String modeChange, List<String> arguments) {
        throw new UnsupportedOperationException("Channel modes are not supported");
    }

    default void setChannelTopic(String channel, String topic) {
        throw new UnsupportedOperationException("Channel topics are not supported");
    }

    default void sendChannelMessage(String channel, String message) {
        throw new UnsupportedOperationException("Channel messages are not supported");
    }

    default void inviteUser(String channel, String targetNumeric) {
        throw new UnsupportedOperationException("Channel invitations are not supported");
    }

    default void setChannelMemberMode(String channel, String targetNumeric, char mode, boolean enabled) {
        throw new UnsupportedOperationException("Channel member modes are not supported");
    }

    default OptionalLong serverLatencyMs(String serverNumeric) {
        return OptionalLong.empty();
    }
}
