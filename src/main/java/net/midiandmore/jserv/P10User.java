package net.midiandmore.jserv;

import java.util.Set;

public record P10User(
        String numeric,
        String nick,
        String ident,
        String host,
        String serverNumeric,
        long signonTimestamp,
        Set<Character> modes,
        String realName,
        String accountName,
        long accountTimestamp,
        long accountId,
        long accountFlags,
        String awayMessage,
        String setIdent,
        String setHost,
        Set<String> cloakTargets,
        String ipAddress) {
    public P10User {
        modes = Set.copyOf(modes);
        cloakTargets = Set.copyOf(cloakTargets);
        ipAddress = ipAddress == null ? "" : ipAddress;
    }

    public P10User(
            String numeric, String nick, String ident, String host, String serverNumeric,
            long signonTimestamp, Set<Character> modes, String realName, String accountName,
            long accountTimestamp, long accountId, long accountFlags, String awayMessage,
            String setIdent, String setHost, Set<String> cloakTargets) {
        this(numeric, nick, ident, host, serverNumeric, signonTimestamp, modes, realName,
                accountName, accountTimestamp, accountId, accountFlags, awayMessage, setIdent,
                setHost, cloakTargets, "");
    }

    public P10User(
            String numeric, String nick, String ident, String host, String serverNumeric,
            long signonTimestamp, Set<Character> modes, String realName) {
        this(numeric, nick, ident, host, serverNumeric, signonTimestamp, modes, realName,
                "", 0, 0, 0, "", "", "", Set.of(), "");
    }
}
