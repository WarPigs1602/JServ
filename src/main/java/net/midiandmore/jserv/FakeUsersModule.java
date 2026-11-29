package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** FAKEUSER, FAKELIST and FAKEKILL; ported from the newserv fakeusers module. */
final class FakeUsersModule implements OperServModule {
    private static final Logger LOG = Logger.getLogger(FakeUsersModule.class.getName());
    private static final long KILL_WAIT = 10;
    private static final long KILL_TIME = 60;
    private static final long RETRY_WAIT = 10;
    private static final int NICKLEN = 30;
    private static final int USERLEN = 10;
    private static final int HOSTLEN = 63;
    private static final int REALLEN = 50;

    private static final class Fake {
        private final String nick;
        private final String ident;
        private final String host;
        private final String realName;
        private String numeric;
        private long lastKill;
        private long nextConnect;

        private Fake(String nick, String ident, String host, String realName) {
            this.nick = nick;
            this.ident = ident;
            this.host = host;
            this.realName = realName;
        }

        private String mask() {
            return nick + "!" + ident + "@" + host + " (" + realName + ")";
        }
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("fakeuser", OperServService.NO_OPER, 4,
                    "Usage: fakeuser nick <ident> <host> <realname>\nCreates a fake user."),
            new Spec("fakelist", OperServService.NO_OPER, 0, "Usage: fakelist\nLists all fake users."),
            new Spec("fakekill", OperServService.NO_OPER, 2, "Usage: fakekill nick\nRemoves a fake user"));

    private final Database database;
    private final Map<String, Fake> fakes = new LinkedHashMap<>();

    FakeUsersModule(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_fakeusers ("
                    + "nick_key VARCHAR(64) PRIMARY KEY, nick VARCHAR(64) NOT NULL, ident VARCHAR(64) NOT NULL, "
                    + "host VARCHAR(128) NOT NULL, realname VARCHAR(128) NOT NULL)");
            try (ResultSet rows = statement.executeQuery("SELECT nick, ident, host, realname FROM jserv_fakeusers")) {
                while (rows.next()) {
                    Fake fake = new Fake(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4));
                    fakes.put(key(fake.nick), fake);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open fake user storage", ex);
        }
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "fakeuser" -> args.length < 1 ? host.usage(context, actor, command) : add(host, context, actor, args);
            case "fakelist" -> list(host, context, actor);
            default -> args.length < 1 ? host.usage(context, actor, command) : kill(host, context, actor, args[0]);
        };
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        for (Fake fake : new ArrayList<>(fakes.values())) {
            if (fake.numeric != null && context.networkState().userByNumeric(fake.numeric).isEmpty()) {
                fake.numeric = null;
            }
            if (fake.numeric == null && now >= fake.nextConnect) {
                connect(host, context, fake, now);
            }
        }
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        if (!(event instanceof P10Event.UserRemoved removed)) {
            return;
        }
        Fake fake = fakes.values().stream()
                .filter(candidate -> removed.user().numeric().equals(candidate.numeric)).findFirst().orElse(null);
        if (fake == null) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        fake.numeric = null;
        if (now - fake.lastKill < KILL_TIME) {
            host.wall(context, OperServService.NO_OPER, OperServService.NL_FAKEUSERS, "Fake user " + fake.mask()
                    + " KILL'ed twice under in " + KILL_TIME + " seconds. Removing.");
            forget(fake);
            return;
        }
        fake.lastKill = now;
        fake.nextConnect = now + KILL_WAIT;
    }

    private void connect(Host host, ServiceContext context, Fake fake, long now) {
        P10User existing = context.networkState().userByNick(fake.nick).orElse(null);
        if (existing != null && (existing.modes().contains('o') || host.isService(context, existing))) {
            forget(fake);
            return;
        }
        try {
            fake.numeric = context.introduceUser(fake.nick, fake.ident, fake.host, "", fake.realName, "id");
        } catch (IllegalStateException ex) {
            // Not synchronized with the uplink yet; the next timer tick tries again.
        } catch (IllegalArgumentException | UnsupportedOperationException ex) {
            LOG.log(Level.FINE, "Unable to introduce fake user " + fake.nick, ex);
            fake.nextConnect = now + RETRY_WAIT;
        }
    }

    private boolean add(Host host, ServiceContext context, P10User actor, String[] args) {
        String nick = args[0];
        if (fakes.containsKey(key(nick))) {
            host.tell(context, actor, "Fake User with nick " + nick + " already found");
            return false;
        }
        String ident = args.length > 1 ? args[1] : nick;
        String fakeHost = args.length > 2 ? args[2]
                : nick + ".fakeusers." + context.networkState().serverByNumeric(context.serverNumeric())
                        .map(P10Server::name).orElse("local");
        String realName = args.length > 3 ? args[3] : nick;
        String problem = validate(nick, ident, fakeHost, realName);
        if (problem != null) {
            host.tell(context, actor, problem);
            return false;
        }
        Fake fake = new Fake(nick, ident, fakeHost, realName);
        persist(fake);
        fakes.put(key(nick), fake);
        host.tell(context, actor, "Added fake user " + nick);
        host.wall(context, OperServService.NO_OPER, OperServService.NL_FAKEUSERS,
                host.describe(actor) + " added fake user: " + fake.mask());
        return true;
    }

    private boolean list(Host host, ServiceContext context, P10User actor) {
        for (Fake fake : fakes.values()) {
            host.tell(context, actor, fake.mask() + (fake.numeric == null ? " - RECONNECTING" : ""));
        }
        long connected = fakes.values().stream().filter(fake -> fake.numeric != null).count();
        host.tell(context, actor, connected + " fakeusers are currently connected");
        return true;
    }

    private boolean kill(Host host, ServiceContext context, P10User actor, String nick) {
        Fake fake = fakes.get(key(nick));
        if (fake == null) {
            host.tell(context, actor, "No Fake User with nick " + nick + " found");
            return false;
        }
        host.tell(context, actor, "Killed fake user " + fake.nick);
        host.wall(context, OperServService.NO_OPER, OperServService.NL_FAKEUSERS,
                "Fake user " + fake.mask() + " removed by " + host.describe(actor));
        String numeric = fake.numeric;
        forget(fake);
        if (numeric != null) {
            try {
                context.quitUser(numeric, "Signing off");
            } catch (IllegalArgumentException ex) {
                LOG.log(Level.FINE, "Fake user already gone", ex);
            }
        }
        return true;
    }

    private void forget(Fake fake) {
        fakes.remove(key(fake.nick));
        fake.numeric = null;
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM jserv_fakeusers WHERE nick_key = ?")) {
            statement.setString(1, key(fake.nick));
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove fake user", ex);
        }
    }

    private void persist(Fake fake) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO jserv_fakeusers (nick_key, nick, ident, host, realname) VALUES (?, ?, ?, ?, ?)")) {
            statement.setString(1, key(fake.nick));
            statement.setString(2, fake.nick);
            statement.setString(3, fake.ident);
            statement.setString(4, fake.host);
            statement.setString(5, fake.realName);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save fake user", ex);
        }
    }

    private static String validate(String nick, String ident, String host, String realName) {
        if (nick.length() > NICKLEN || !nick.matches("[A-Za-z\\[\\]\\\\`_^{|}][A-Za-z0-9\\[\\]\\\\`_^{|}-]*")) {
            return "Invalid nickname.";
        }
        if (ident.length() > USERLEN || !ident.matches("[A-Za-z0-9._~-]+")) {
            return "Invalid ident.";
        }
        if (host.length() > HOSTLEN || !host.matches("[A-Za-z0-9.:-]+")) {
            return "Invalid host.";
        }
        if (realName.length() > REALLEN || realName.chars().anyMatch(Character::isISOControl)) {
            return "Invalid realname (max " + REALLEN + " characters).";
        }
        return null;
    }

    private static String key(String nick) {
        return nick.toLowerCase(Locale.ROOT);
    }
}
