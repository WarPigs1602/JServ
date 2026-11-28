package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

final class NickHistoryService implements P10Service {
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("HISTORY", "HISTORY <nick>", "Show recent history entries for a nick."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("WHOWAS", "WHOWAS <nick>", "Show the most recent record for a nick."));

    private record Entry(String nick, String realName, long seenAt, String reason, String renamedTo) {
    }

    private final Database database;
    private final long retentionSeconds;

    NickHistoryService(Database database, int retentionDays) {
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new IllegalArgumentException("Nick history retentionDays must be between 1 and 3650");
        }
        this.database = database;
        this.retentionSeconds = retentionDays * 24L * 60 * 60;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_nick_history ("
                    + "id " + database.autoIncrementKey() + ", nick_key VARCHAR(64) NOT NULL, "
                    + "nick VARCHAR(64) NOT NULL, real_name VARCHAR(255) NOT NULL, "
                    + "seen_at BIGINT NOT NULL, reason VARCHAR(255) NOT NULL, renamed_to VARCHAR(64) NOT NULL)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_nick_history_lookup "
                    + "ON jserv_nick_history (nick_key, seen_at)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize nick history storage", ex);
        }
    }

    @Override
    public synchronized void onMessage(
            ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        String[] parts = message.trim().split("\\s+", 2);
        if (parts.length == 0 || parts[0].isEmpty()) {
            context.reply(sourceNumeric, "Use HELP to list available commands.");
            return;
        }
        switch (parts[0].toUpperCase(Locale.ROOT)) {
            case "HELP" -> {
                if (parts.length == 2) {
                    ServiceCommandHelp.help(context, sourceNumeric, "NickHistory", COMMANDS, parts[1]);
                } else {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "NickHistory", COMMANDS);
                }
            }
            case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                    context, sourceNumeric, "NickHistory", COMMANDS);
            case "WHOWAS" -> showHistory(context, sourceNumeric, parts, true);
            case "HISTORY" -> showHistory(context, sourceNumeric, parts, false);
            default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
        }
    }

    @Override
    public List<ApiFunction> apiFunctions() {
        return List.of(new ApiFunction("history", "Return recent history entries of a nick.",
                List.of(ApiFunction.Param.required("nick", "Nick to look up"),
                        ApiFunction.Param.optional("limit", "Maximum entries, 1 to 50 (default 5)")),
                (context, arguments) -> {
                    int limit = 5;
                    if (arguments.containsKey("limit")) {
                        try {
                            limit = Integer.parseInt(arguments.get("limit").get(0));
                        } catch (NumberFormatException ex) {
                            throw new IllegalArgumentException("limit must be a number");
                        }
                        if (limit < 1 || limit > 50) {
                            throw new IllegalArgumentException("limit must be between 1 and 50");
                        }
                    }
                    jakarta.json.JsonArrayBuilder entries = jakarta.json.Json.createArrayBuilder();
                    synchronized (this) {
                        for (Entry entry : find(arguments.get("nick").get(0), limit)) {
                            entries.add(jakarta.json.Json.createObjectBuilder()
                                    .add("nick", entry.nick())
                                    .add("realName", entry.realName())
                                    .add("seenAt", entry.seenAt())
                                    .add("reason", entry.reason())
                                    .add("renamedTo", entry.renamedTo()));
                        }
                    }
                    return jakarta.json.Json.createObjectBuilder().add("entries", entries).build();
                }));
    }

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.NickChanged change) {
            record(change.previous(), "changed nick", change.current().nick());
        } else if (event instanceof P10Event.UserRemoved removal) {
            record(removal.user(), "disconnected", "");
        }
    }

    private void record(P10User user, String reason, String renamedTo) {
        long now = Instant.now().getEpochSecond();
        String sql = "INSERT INTO jserv_nick_history "
                + "(nick_key, nick, real_name, seen_at, reason, renamed_to) VALUES (?, ?, ?, ?, ?, ?)";
        String nick = limit(clean(user.nick()), 64);
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(nick));
            statement.setString(2, nick);
            statement.setString(3, limit(clean(user.realName()), 255));
            statement.setLong(4, now);
            statement.setString(5, limit(clean(reason), 255));
            statement.setString(6, limit(clean(renamedTo), 64));
            statement.executeUpdate();
            try (PreparedStatement purge = connection.prepareStatement(
                    "DELETE FROM jserv_nick_history WHERE seen_at < ?")) {
                purge.setLong(1, now - retentionSeconds);
                purge.executeUpdate();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to write nick history", ex);
        }
    }

    private void showHistory(ServiceContext context, String numeric, String[] parts, boolean latestOnly) {
        if (parts.length < 2 || parts[1].isBlank()) {
            context.reply(numeric, "Usage: " + (latestOnly ? "WHOWAS" : "HISTORY") + " <nick>");
            return;
        }
        List<Entry> entries = find(parts[1], latestOnly ? 1 : 5);
        if (entries.isEmpty()) {
            context.reply(numeric, "No history found for " + clean(parts[1]) + ".");
            return;
        }
        for (Entry entry : entries) {
            String result = entry.nick() + (entry.realName().isBlank() ? "" : " (" + entry.realName() + ")")
                    + "; seen " + TIME_FORMAT.format(Instant.ofEpochSecond(entry.seenAt()));
            if (!entry.renamedTo().isBlank()) {
                result += "; changed nick to " + entry.renamedTo();
            } else if (!entry.reason().isBlank()) {
                result += "; " + entry.reason();
            }
            context.reply(numeric, result);
        }
    }

    private List<Entry> find(String nick, int limit) {
        String sql = "SELECT nick, real_name, seen_at, reason, renamed_to FROM jserv_nick_history "
                + "WHERE nick_key = ? AND seen_at >= ? ORDER BY seen_at DESC, id DESC LIMIT ?";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(nick));
            statement.setLong(2, Instant.now().getEpochSecond() - retentionSeconds);
            statement.setInt(3, limit);
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<Entry> entries = new java.util.ArrayList<>();
                while (rows.next()) {
                    entries.add(new Entry(rows.getString(1), rows.getString(2), rows.getLong(3),
                            rows.getString(4), rows.getString(5)));
                }
                return List.copyOf(entries);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to query nick history", ex);
        }
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
    }

    private static String limit(String value, int maximumLength) {
        return value.substring(0, Math.min(value.length(), maximumLength));
    }
}
