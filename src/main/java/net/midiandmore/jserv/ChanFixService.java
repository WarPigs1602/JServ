package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class ChanFixService implements P10Service {
    private static final long SCORE_FLUSH_SECONDS = 60;
    private static final int SCORE_WINDOW_DAYS = 30;
    private static final int MAX_SCORES = 10;
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("FIX", "FIX <#channel>",
                    "Restore operator status to the highest-scoring member of an opless channel."),
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SCORE", "SCORE <#channel>", "Show channel operator scores."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."));

    private record ScoreKey(String channel, String identity, long day) {
    }

    private record Score(String identity, String nick, long seconds) {
    }

    private final Database database;
    private final long minimumScoreSeconds;
    private final Map<ScoreKey, Long> pending = new HashMap<>();
    private final Map<ScoreKey, String> pendingNicks = new HashMap<>();
    private long lastFlush;

    ChanFixService(Database database, long minimumScoreSeconds) {
        if (minimumScoreSeconds < 1) {
            throw new IllegalArgumentException("ChanFix minimumScoreSeconds must be positive");
        }
        this.database = database;
        this.minimumScoreSeconds = minimumScoreSeconds;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_chanfix_scores ("
                    + "channel_key VARCHAR(64) NOT NULL, identity_key VARCHAR(128) NOT NULL, "
                    + "score_day BIGINT NOT NULL, display_nick VARCHAR(64) NOT NULL, "
                    + "score_seconds BIGINT NOT NULL, "
                    + "PRIMARY KEY (channel_key, identity_key, score_day))");
            try (PreparedStatement purge = connection.prepareStatement(
                    "DELETE FROM jserv_chanfix_scores WHERE score_day < ?")) {
                purge.setLong(1, firstScoreDay());
                purge.executeUpdate();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize ChanFix storage", ex);
        }
    }

    @Override
    public synchronized void onMessage(
            ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        P10User requester = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (requester == null) {
            return;
        }
        String[] parts = message.trim().split("\\s+", 2);
        if (parts.length == 0 || parts[0].isEmpty()) {
            context.reply(sourceNumeric, "Use HELP to list available commands.");
            return;
        }
        switch (parts[0].toUpperCase(Locale.ROOT)) {
            case "HELP" -> {
                if (parts.length == 2) {
                    ServiceCommandHelp.help(context, sourceNumeric, "ChanFix", COMMANDS, parts[1]);
                } else {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "ChanFix", COMMANDS);
                }
            }
            case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                    context, sourceNumeric, "ChanFix", COMMANDS);
            case "SCORE" -> showScores(context, requester, parts);
            case "FIX" -> fix(context, requester, parts);
            default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
        }
    }

    @Override
    public synchronized void onTimer(ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        long scoreDay = now / 86_400;
        for (P10Channel channel : context.networkState().channels()) {
            for (String numeric : channel.memberNumerics()) {
                if (!isOperator(channel.memberModes().getOrDefault(numeric, Set.of()))) {
                    continue;
                }
                P10User user = context.networkState().userByNumeric(numeric).orElse(null);
                if (user == null || user.serverNumeric().equals(context.serverNumeric())) {
                    continue;
                }
                String identity = identityKey(user);
                ScoreKey scoreKey = new ScoreKey(key(channel.name()), identity, scoreDay);
                pending.merge(scoreKey, 1L, Long::sum);
                pendingNicks.put(scoreKey, user.nick());
            }
        }
        if (now - lastFlush >= SCORE_FLUSH_SECONDS || pending.size() >= 1000) {
            flushScores();
            lastFlush = now;
        }
    }

    private void showScores(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length < 2) {
            context.reply(requester.numeric(), "Usage: SCORE <#channel>");
            return;
        }
        P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
        if (channel == null || isHiddenFrom(channel, requester.numeric())) {
            context.reply(requester.numeric(), "Unknown channel: " + clean(parts[1]));
            return;
        }
        flushScores();
        List<Score> scores = scores(channel.name(), MAX_SCORES);
        if (scores.isEmpty()) {
            context.reply(requester.numeric(), "No operator history for " + channel.name() + ".");
            return;
        }
        context.reply(requester.numeric(), "ChanFix scores for " + channel.name() + ":");
        for (Score score : scores) {
            context.reply(requester.numeric(), score.nick() + " - " + score.seconds() + " seconds");
        }
    }

    private void fix(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length < 2) {
            context.reply(requester.numeric(), "Usage: FIX <#channel>");
            return;
        }
        P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
        if (channel == null) {
            context.reply(requester.numeric(), "Unknown channel: " + clean(parts[1]));
            return;
        }
        if (!channel.memberNumerics().contains(requester.numeric())) {
            context.reply(requester.numeric(), "You must be on the channel to request a fix.");
            return;
        }
        if (isHiddenFrom(channel, requester.numeric())) {
            context.reply(requester.numeric(), "Unknown channel: " + clean(parts[1]));
            return;
        }
        if (channel.memberModes().values().stream().anyMatch(ChanFixService::isOperator)) {
            context.reply(requester.numeric(), "That channel already has operators.");
            return;
        }
        if (context.networkState().servers().stream()
                .anyMatch(server -> server.linkState() != P10Server.LinkState.LINKED)) {
            context.reply(requester.numeric(), "A server split is in progress; try again when the network is stable.");
            return;
        }

        flushScores();
        Map<String, P10User> candidates = new HashMap<>();
        for (String numeric : channel.memberNumerics()) {
            P10User user = context.networkState().userByNumeric(numeric).orElse(null);
            if (user != null) {
                candidates.put(identityKey(user), user);
            }
        }
        Score selected = candidates.keySet().stream()
                .map(identity -> score(channel.name(), identity))
                .filter(java.util.Objects::nonNull)
                .filter(score -> score.seconds() >= minimumScoreSeconds)
                .max(java.util.Comparator.comparingLong(Score::seconds))
                .orElse(null);
        if (selected == null) {
            context.reply(requester.numeric(), "No channel member has the required "
                    + minimumScoreSeconds + " seconds of operator history.");
            return;
        }
        P10User target = candidates.get(selected.identity());
        context.setChannelMemberMode(channel.name(), target.numeric(), 'o', true);
        context.reply(requester.numeric(), target.nick() + " has been granted channel operator status.");
    }

    private List<Score> scores(String channel, int limit) {
        String sql = "SELECT identity_key, display_nick, score_day, score_seconds FROM jserv_chanfix_scores "
                + "WHERE channel_key = ? AND score_day >= ? ORDER BY score_day DESC";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setLong(2, firstScoreDay());
            try (ResultSet rows = statement.executeQuery()) {
                Map<String, Score> aggregated = new HashMap<>();
                while (rows.next()) {
                    String identity = rows.getString(1);
                    Score previous = aggregated.get(identity);
                    if (previous == null) {
                        aggregated.put(identity, new Score(identity, rows.getString(2), rows.getLong(4)));
                    } else {
                        aggregated.put(identity, new Score(identity, previous.nick(),
                                Math.addExact(previous.seconds(), rows.getLong(4))));
                    }
                }
                return aggregated.values().stream()
                        .sorted(java.util.Comparator.comparingLong(Score::seconds).reversed()
                                .thenComparing(Score::nick, String.CASE_INSENSITIVE_ORDER))
                        .limit(limit)
                        .toList();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to query ChanFix scores", ex);
        }
    }

    private Score score(String channel, String identity) {
        String sql = "SELECT score_seconds FROM jserv_chanfix_scores "
                + "WHERE channel_key = ? AND identity_key = ? AND score_day >= ?";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, identity);
            statement.setLong(3, firstScoreDay());
            try (ResultSet row = statement.executeQuery()) {
                long total = 0;
                boolean found = false;
                while (row.next()) {
                    total = Math.addExact(total, row.getLong(1));
                    found = true;
                }
                return found ? new Score(identity, "", total) : null;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to query ChanFix score", ex);
        }
    }

    private void flushScores() {
        if (pending.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO jserv_chanfix_scores "
                + "(channel_key, identity_key, score_day, display_nick, score_seconds) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (channel_key, identity_key, score_day) DO UPDATE SET "
                + "display_nick = EXCLUDED.display_nick, "
                + "score_seconds = jserv_chanfix_scores.score_seconds + EXCLUDED.score_seconds";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            for (Map.Entry<ScoreKey, Long> score : pending.entrySet()) {
                statement.setString(1, score.getKey().channel());
                statement.setString(2, score.getKey().identity());
                statement.setLong(3, score.getKey().day());
                statement.setString(4, pendingNicks.getOrDefault(score.getKey(), "unknown"));
                statement.setLong(5, score.getValue());
                statement.addBatch();
            }
            statement.executeBatch();
            try (PreparedStatement purge = connection.prepareStatement(
                    "DELETE FROM jserv_chanfix_scores WHERE score_day < ?")) {
                purge.setLong(1, firstScoreDay());
                purge.executeUpdate();
            }
            connection.commit();
            pending.clear();
            pendingNicks.clear();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to persist ChanFix scores", ex);
        }
    }

    private static boolean isOperator(Set<Character> modes) {
        return modes.contains('o') || modes.contains('y') || modes.contains('q') || modes.contains('a');
    }

    private static boolean isHiddenFrom(P10Channel channel, String numeric) {
        return (channel.modes().contains('p') || channel.modes().contains('s'))
                && !channel.memberNumerics().contains(numeric);
    }

    private static String identityKey(P10User user) {
        return user.accountName().isBlank()
                ? "nick:" + key(user.nick())
                : "account:" + key(user.accountName());
    }

    private static long firstScoreDay() {
        return Instant.now().getEpochSecond() / 86_400 - SCORE_WINDOW_DAYS + 1;
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static String clean(String value) {
        return value.replaceAll("\\p{Cntrl}", " ");
    }
}
