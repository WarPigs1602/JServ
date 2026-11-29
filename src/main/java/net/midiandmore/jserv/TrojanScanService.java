package net.midiandmore.jserv;

import com.google.re2j.Matcher;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Trojan and worm scanner; ported from the newserv trojanscan module. A swarm of clients (introduced like the
 * OperServ patrol clients) joins large channels in turn and listens to channel and private traffic. Text that
 * matches a phrase of a known worm is reported to the report channel and, for worms that allow it, the sender
 * is G-Lined. The worms, phrases, channels and staff live in the {@code jserv_trojanscan_*} tables.
 */
public final class TrojanScanService implements P10Service {
    private static final Logger LOG = Logger.getLogger(TrojanScanService.class.getName());
    private static final String VERSION = "2.73";
    private static final String VERSION_DETECT = "\u0001VERSION";
    private static final int FIRST_OFFENSE_HOURS = 12;
    private static final int EPIDEMIC_MULTIPLIER = 20;
    private static final int MAX_GLINE_HOURS = 7 * 24;
    private static final int CREATE_PER_TICK = 25;
    private static final int MAX_KICK_REJOINS = 3;
    private static final int MAX_CAT_LINES = 60;
    private static final long INITIAL_FILL_DELAY = 60;
    private static final long SETTINGS_INTERVAL = 60;
    private static final long PURGE_INTERVAL = 3600;

    // Command access requirements, as in the original module.
    private static final int UNAUTHED = 0x01;
    private static final int STAFF = 0x02;
    private static final int OPER = 0x04;
    private static final int DEVELOPER = 0x08;
    private static final int CAT = 0x10;
    private static final int WEBSITE = 0x20;
    private static final int TEAMLEADER = 0x40;

    private record Command(String name, int acl, int maxParams, List<String> help) {
        private Command(String name, int acl, int maxParams, String... help) {
            this(name, acl, maxParams, List.of(help));
        }
    }

    private static final List<Command> COMMANDS = List.of(
            new Command("showcommands", UNAUTHED, 0, "Syntax: showcommands", "Pretty obvious."),
            new Command("help", UNAUTHED, 1, "Syntax: help <command name>", "Gives help on commands."),
            new Command("hello", UNAUTHED | OPER, 1, "Syntax: hello ?nickname?", "Creates a new user."),
            new Command("join", STAFF, 1, "Syntax: join <#channel>", "Orders a clone to join supplied channel."),
            new Command("chanlist", STAFF, 0, "Syntax: chanlist", "Displays bots current channel list."),
            new Command("whois", STAFF, 1, "Syntax: whois <nickname or #authname>",
                    "Displays information on given user."),
            new Command("changelev", STAFF | OPER, 2, "Syntax: changelev <nickname or #authname> <flags>",
                    "Changes access flags of selected user to supplied input.", "+d -> developer",
                    "+t -> team leader", "+s -> staff", "+w -> web management", "+c -> cat access"),
            new Command("deluser", TEAMLEADER | OPER, 2, "Syntax: deluser <nickname or #authname>",
                    "Deletes selected user from my database."),
            new Command("mew", STAFF, 2, "Syntax: mew <#channel or nickname> <nickname>",
                    "Gracefully mews at target in selected channel or query."),
            new Command("status", STAFF | OPER, 0, "Syntax: status",
                    "Gives statistical information about the bot."),
            new Command("listusers", TEAMLEADER, 0, "Syntax: listusers", "Displays all users with their flags."),
            new Command("rehash", WEBSITE, 0, "Syntax: rehash", "Reloads bot database."),
            new Command("cat", OPER, 1, "Syntax: cat <#channel or nickname>", "Shows the almightly cat."),
            new Command("reschedule", DEVELOPER | OPER, 0, "Syntax: reschedule",
                    "Recalculates bots schedule."),
            new Command("worms", STAFF, 0, "Syntax: worms", "Lists the worms and how they are handled."),
            new Command("phrases", STAFF, 1, "Syntax: phrases ?wormid?", "Lists the phrases (of one worm)."),
            new Command("addworm", WEBSITE, 1, "Syntax: addworm <name>",
                    "Adds a worm that is only monitored until it is changed with SETWORM."),
            new Command("setworm", WEBSITE, 3, "Syntax: setworm <wormid> <option> <value>",
                    "Options: name <text>, gline user|host|monitor, priv 0|1 (private messages),",
                    "chans 0|1 (channel messages and part reasons), epidemic 0|1, data <text> (removal info;",
                    "required before a worm may be G-Lined)."),
            new Command("delworm", WEBSITE, 1, "Syntax: delworm <wormid>", "Deletes a worm and its phrases."),
            new Command("addphrase", WEBSITE, 2, "Syntax: addphrase <wormid> <regex>",
                    "Adds a phrase (RE2 syntax, case insensitive). A first group is shown in reports."),
            new Command("delphrase", WEBSITE, 1, "Syntax: delphrase <phraseid>", "Deletes a phrase."),
            new Command("addchan", WEBSITE, 2, "Syntax: addchan <#channel> ?exempt?",
                    "Always scans the channel, or never scans it when exempt is given."),
            new Command("delchan", WEBSITE, 1, "Syntax: delchan <#channel>", "Removes a channel from the list."));

    /** One swarm member; the numeric is null while the client is gone. */
    private static final class Slot {
        private final boolean watch;
        private String numeric;
        private int remaining;
        private int sitting;
        private long regenAt;

        private Slot(boolean watch) {
            this.watch = watch;
        }
    }

    /** A normal clone sitting in a channel for a while. */
    private static final class Visit {
        private final String channel;
        private final Slot slot;
        private final long partAt;
        private long rejoinAt;
        private int kicks;

        private Visit(String channel, Slot slot, long partAt) {
            this.channel = channel;
            this.slot = slot;
            this.partAt = partAt;
        }
    }

    private final ServiceDefinition definition;
    private final TrojanScanStore store;
    private final GlineStore glines;
    private final String reportChannel;
    private final int maxChans;
    private final int cycleTime;
    private final long partTime;
    private final int maxUsers;
    private final int minChanSize;
    private final String url;
    private final String catFile;
    private final boolean logUnknown;
    private final long unknownLogDays;
    private final List<Slot> normalSlots = new ArrayList<>();
    private final List<Slot> watchSlots = new ArrayList<>();
    private final Map<String, Slot> byNumeric = new HashMap<>();
    private final List<Visit> visits = new ArrayList<>();
    private final Map<String, Slot> watched = new HashMap<>();
    private final Map<String, List<Slot>> presence = new HashMap<>();
    private final Set<String> reportedEmpty = new HashSet<>();
    private volatile TrojanScanStore.Rules rules = new TrojanScanStore.Rules(List.of(), Map.of(), List.of());
    private boolean channelPhrases;
    private String versionReply = TrojanScanStore.DEFAULT_VERSION_REPLY;
    private boolean ready;
    private boolean swarmCreated;
    private boolean filled;
    private List<String> channelList = List.of();
    private int joinIndex;
    private long joinInterval = 60;
    private long nextJoin;
    private long nextFill;
    private long nextSettings;
    private long nextPurge;
    private long detections;
    private long glinesSet;

    public TrojanScanService(ServiceDefinition definition, Database database) {
        this.definition = definition;
        Map<String, String> options = definition.options();
        this.reportChannel = options.getOrDefault("reportChannel", "#trojanscan");
        this.maxChans = Math.max(1, number(options, "maxchans", 750));
        this.cycleTime = Math.max(1, number(options, "cycletime", 16000));
        this.partTime = Math.max(1, number(options, "parttime", 2600));
        this.maxUsers = Math.max(1, number(options, "maxusers", 20));
        this.minChanSize = Math.max(1, number(options, "minchansize", 150));
        this.url = options.getOrDefault("url", "").trim();
        this.catFile = options.getOrDefault("catFile", "").trim();
        this.logUnknown = Boolean.parseBoolean(options.getOrDefault("logUnknown", "true"));
        this.unknownLogDays = Math.max(1, number(options, "unknownLogDays", 30));
        if (cycleTime / maxChans < 1) {
            throw new IllegalArgumentException(
                    "TrojanScan: cycletime / maxchans must be at least 1; increase cycletime or decrease maxchans");
        }
        if (!reportChannel.startsWith("#") || reportChannel.chars().anyMatch(c -> c == ',' || c == ' ' || c == ':')) {
            throw new IllegalArgumentException("TrojanScan: reportChannel must be a channel name");
        }
        for (int index = 0; index < Math.max(0, number(options, "clones", 75)); index++) {
            normalSlots.add(new Slot(false));
        }
        for (int index = 0; index < Math.max(0, number(options, "watchClones", 75)); index++) {
            watchSlots.add(new Slot(true));
        }
        this.store = new TrojanScanStore(database);
        this.glines = GlineStore.shared(database);
        reload();
    }

    private static int number(Map<String, String> options, String key, int fallback) {
        try {
            return Integer.parseInt(options.getOrDefault(key, "").trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private void reload() {
        TrojanScanStore.Rules loaded = store.loadRules();
        channelPhrases = loaded.phrases().stream().anyMatch(phrase -> phrase.worm().hitChans());
        rules = loaded;
        versionReply = store.settings().getOrDefault("versionreply", TrojanScanStore.DEFAULT_VERSION_REPLY);
    }

    @Override
    public List<String> burstChannels() {
        return List.of(reportChannel);
    }

    @Override
    public char burstChannelMode() {
        return 'o';
    }

    // ------------------------------------------------------------------- events

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.ServerLinked) {
            ready = true;
        } else if (event instanceof P10Event.UserRemoved removed) {
            Slot slot = byNumeric.get(removed.user().numeric());
            if (slot != null) {
                lost(slot);
            }
        } else if (event instanceof P10Event.UserKicked kicked) {
            kicked(kicked);
        } else if (event instanceof P10Event.MessageReceived received) {
            message(context, received);
        } else if (event instanceof P10Event.UserParted parted && channelPhrases && !parted.reason().isBlank()
                && !byNumeric.containsKey(parted.user().numeric())) {
            process(context, parted.user(), parted.channel().name(), 'P', parted.reason());
        }
    }

    private void message(ServiceContext context, P10Event.MessageReceived received) {
        String target = received.target();
        List<Slot> listeners;
        char type;
        if (target.startsWith("#")) {
            listeners = presence.get(target.toLowerCase(Locale.ROOT));
            type = received.notice() ? 'N' : 'M';
        } else {
            Slot slot = byNumeric.get(target);
            listeners = slot == null ? null : List.of(slot);
            type = received.notice() ? 'n' : 'm';
        }
        if (listeners == null || listeners.isEmpty() || byNumeric.containsKey(received.sourceNumeric())) {
            return;
        }
        P10User sender = context.networkState().userByNumeric(received.sourceNumeric()).orElse(null);
        if (sender == null || sender.nick().length() < 2) {
            return;
        }
        String text = received.message();
        if (!received.notice() && isVersionRequest(text)) {
            for (Slot slot : listeners) {
                versionReply(context, slot, sender);
            }
            return;
        }
        process(context, sender, target.startsWith("#") ? target : null, type, text);
    }

    private static boolean isVersionRequest(String text) {
        return text.startsWith(VERSION_DETECT) && (text.length() == VERSION_DETECT.length()
                || " \u0001".indexOf(text.charAt(VERSION_DETECT.length())) >= 0);
    }

    private void versionReply(ServiceContext context, Slot slot, P10User sender) {
        P10User clone = context.networkState().userByNumeric(slot.numeric).orElse(null);
        if (clone == null) {
            return;
        }
        boolean staff = sender.modes().contains('o');
        if (!staff && !sender.accountName().isBlank()) {
            int level = store.userLevel(sender.accountName());
            staff = level != -1 && (level & (TrojanScanStore.STAFF | TrojanScanStore.TEAMLEADER
                    | TrojanScanStore.DEVELOPER)) != 0;
        }
        try {
            if (staff) {
                context.noticeAs(slot.numeric, sender.numeric(), "\u0001VERSION T clone, check T for confirmation.\u0001");
                context.notice(sender.numeric(), "\u0001VERSION " + clone.nick() + " is part of my swarm.\u0001");
            } else {
                context.noticeAs(slot.numeric, sender.numeric(), "\u0001VERSION " + versionReply + "\u0001");
            }
        } catch (RuntimeException ex) {
            LOG.log(Level.FINE, "Unable to answer a CTCP VERSION request", ex);
        }
    }

    private void kicked(P10Event.UserKicked kicked) {
        Slot slot = byNumeric.get(kicked.user().numeric());
        if (slot == null) {
            return;
        }
        String channel = kicked.channel().name();
        if (slot.watch) {
            if (watched.get(channel.toLowerCase(Locale.ROOT)) == slot) {
                watched.remove(channel.toLowerCase(Locale.ROOT));
            }
        } else {
            for (Visit visit : visits) {
                if (visit.slot == slot && visit.channel.equalsIgnoreCase(channel)) {
                    visit.kicks++;
                    visit.rejoinAt = now() + 1;
                }
            }
        }
        rebuildPresence();
    }

    /** The client left the network (killed, or the link was lost). */
    private void lost(Slot slot) {
        if (slot.numeric != null) {
            byNumeric.remove(slot.numeric);
        }
        slot.numeric = null;
        slot.remaining = 0;
        slot.sitting = 0;
        slot.regenAt = now() + 1;
        visits.removeIf(visit -> visit.slot == slot);
        watched.values().removeIf(candidate -> candidate == slot);
        rebuildPresence();
    }

    private void rebuildPresence() {
        presence.clear();
        for (Visit visit : visits) {
            if (visit.rejoinAt == 0) {
                presence.computeIfAbsent(visit.channel.toLowerCase(Locale.ROOT), key -> new ArrayList<>())
                        .add(visit.slot);
            }
        }
        watched.forEach((channel, slot) -> presence.computeIfAbsent(channel, key -> new ArrayList<>()).add(slot));
    }

    // ----------------------------------------------------------------- scanning

    private static String stripCodes(String text) {
        String stripped = text.replaceAll("\u0003(?:\\d{1,2}(?:,\\d{1,2})?)?", "")
                .replaceAll("[\u0002\u000f\u0016\u001f]", "");
        return stripped.length() > 512 ? stripped.substring(0, 512) : stripped;
    }

    private void process(ServiceContext context, P10User sender, String channel, char type, String raw) {
        if (sender.serverNumeric().equals(context.serverNumeric()) || sender.nick().length() < 2
                || sender.modes().contains('k')) {
            return;
        }
        String text = stripCodes(raw);
        boolean privateType = type == 'm' || type == 'n' || type == 's';
        for (TrojanScanStore.Phrase phrase : rules.phrases()) {
            TrojanScanStore.Worm worm = phrase.worm();
            if (privateType ? !worm.hitPriv() : !worm.hitChans()) {
                continue;
            }
            Matcher matcher = phrase.regex().matcher(text);
            if (matcher.find()) {
                String group = matcher.groupCount() >= 1 && matcher.group(1) != null ? matcher.group(1) : "";
                matched(context, channel, sender, phrase, type, group);
                return;
            }
        }
        if (privateType && logUnknown) {
            store.addUnknown(text, sender.nick() + "!" + sender.ident() + "@" + sender.host());
        }
    }

    private void matched(ServiceContext context, String channel, P10User sender, TrojanScanStore.Phrase phrase,
            char type, String matchText) {
        TrojanScanStore.Worm worm = phrase.worm();
        detections++;
        String who = sender.nick() + "!" + sender.ident() + "@" + sender.host();
        String where = type == 'N' || type == 'M' || type == 'P' ? " #: " + channel : "";
        String match = matchText.isEmpty() ? "" : " --: " + matchText;
        boolean glining = !worm.monitor() && (worm.glineHost() || worm.glineUser());
        String mask = "<no mask>";
        int users = -1;
        if (glining) {
            boolean ipv4 = GlineStore.parseCidr(sender.ipAddress()) != null;
            String address = ipv4 ? sender.ipAddress() : sender.host();
            mask = (worm.glineUser() ? sender.ident() : "*") + "@" + address;
            users = 0;
            for (P10User user : context.networkState().users()) {
                if (user.serverNumeric().equals(context.serverNumeric())) {
                    continue;
                }
                boolean sameAddress = ipv4 ? sender.ipAddress().equals(user.ipAddress())
                        : user.host().equalsIgnoreCase(address);
                if (sameAddress && (!worm.glineUser() || user.ident().equalsIgnoreCase(sender.ident()))) {
                    users++;
                }
            }
        }
        if (users == 0) {
            report(context, "w: user " + who + " triggered infection monitor, yet no hosts found at stage 2 -- worm: "
                    + worm.name());
            return;
        }
        if (glining && users > maxUsers) {
            report(context, "w: not glining " + who + " due to too many users (" + users + ") with mask: " + mask
                    + " -- worm: " + worm.name() + ")");
            return;
        }
        if (glining && !worm.hasData()) {
            report(context, "w: not glining " + who + " due to too lack of removal data with mask: " + mask + " ("
                    + users + " users) -- worm: " + worm.name() + ")");
            return;
        }
        if (glining && (sender.modes().contains('o') || context.networkState().serverByNumeric(sender.serverNumeric())
                .map(server -> server.modes().contains('s')).orElse(false))) {
            report(context, "w: not glining " + who + " because the user is an operator or on a services server --"
                    + " worm: " + worm.name());
            return;
        }
        if (!glining) {
            report(context, "m: t: " + type + " u: " + who + where + " w: " + worm.name() + " p: " + phrase.id()
                    + match);
            return;
        }
        int frequency = store.hitCount(sender.host(), true) + 1;
        long hours = Math.min((long) FIRST_OFFENSE_HOURS * frequency * (worm.epidemic() ? EPIDEMIC_MULTIPLIER : 1),
                MAX_GLINE_HOURS);
        store.addHit(sender.nick(), sender.ident(), sender.host(), phrase.id(), type, true);
        String reason = "You (" + who + ") are infected with a trojan (" + worm.name() + "/" + phrase.id() + ")"
                + (url.isEmpty() ? "" : ", see " + url + worm.id() + " for details") + " - banned for " + hours
                + " hours";
        if (AutoGline.set(context, glines, "trojanscan", mask, hours * 3600, reason)) {
            glinesSet++;
        }
        report(context, "g: " + mask + " t: " + type + " u: " + who + where + " c: " + users + " w: " + worm.name()
                + (worm.epidemic() ? "(E)" : "") + " p: " + phrase.id() + " f: " + frequency + match);
    }

    private void report(ServiceContext context, String text) {
        String clean = text.replaceAll("\\p{Cntrl}", "?");
        if (clean.length() > 400) {
            clean = clean.substring(0, 400);
        }
        try {
            context.sendChannelMessage(reportChannel, clean);
        } catch (RuntimeException ex) {
            LOG.log(Level.FINE, "Unable to report to {0}: {1}", new Object[] {reportChannel, clean});
        }
    }

    // -------------------------------------------------------------------- swarm

    @Override
    public synchronized void onTimer(ServiceContext context) {
        if (!ready) {
            return;
        }
        long now = now();
        try {
            reconcile(context);
            createSwarm(context, now);
            partDue(context, now);
            rejoinDue(context, now);
            if (swarmCreated) {
                schedule(context, now);
            }
            maintenance(context, now);
        } catch (IllegalStateException ex) {
            LOG.log(Level.FINE, "TrojanScan timer skipped", ex);
        }
    }

    private void reconcile(ServiceContext context) {
        for (Slot slot : new ArrayList<>(byNumeric.values())) {
            if (context.networkState().userByNumeric(slot.numeric).isEmpty()) {
                lost(slot);
            }
        }
    }

    private void createSwarm(ServiceContext context, long now) {
        int created = 0;
        boolean missing = false;
        for (List<Slot> pool : List.of(normalSlots, watchSlots)) {
            for (Slot slot : pool) {
                if (slot.numeric != null) {
                    continue;
                }
                if (created < CREATE_PER_TICK && now >= slot.regenAt && generate(context, slot)) {
                    created++;
                } else {
                    missing = true;
                }
            }
        }
        if (!missing && !swarmCreated) {
            swarmCreated = true;
            nextFill = now + INITIAL_FILL_DELAY;
            report(context, "n: swarm (" + (normalSlots.size() + watchSlots.size()) + " clones) created.");
        }
    }

    private boolean generate(ServiceContext context, Slot slot) {
        try {
            slot.numeric = PatrolModule.generateClone(context);
            slot.remaining = ThreadLocalRandom.current().nextInt(5, 101);
            slot.sitting = 0;
            byNumeric.put(slot.numeric, slot);
            return true;
        } catch (IllegalStateException | IllegalArgumentException ex) {
            slot.numeric = null;
            slot.regenAt = now() + 10;
            return false;
        }
    }

    private void quit(ServiceContext context, Slot slot) {
        String numeric = slot.numeric;
        lost(slot);
        slot.regenAt = 0;
        if (numeric != null && context.networkState().userByNumeric(numeric).isPresent()) {
            try {
                context.quitUser(numeric, "Signing off");
            } catch (RuntimeException ex) {
                // Already gone.
            }
        }
    }

    /** Picks a client of the requested kind; normal clients that used up their joins are replaced. */
    private Slot select(ServiceContext context, boolean watch) {
        List<Slot> pool = watch ? watchSlots : normalSlots;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 200 && !pool.isEmpty(); attempt++) {
            Slot slot = pool.get(random.nextInt(pool.size()));
            if (slot.numeric == null) {
                continue;
            }
            if (slot.remaining > 0) {
                return slot;
            }
            if (!watch && slot.sitting == 0) {
                quit(context, slot);
                if (generate(context, slot)) {
                    return slot;
                }
            }
        }
        return null;
    }

    private boolean banned(ServiceContext context, Slot slot, P10Channel channel) {
        P10User clone = context.networkState().userByNumeric(slot.numeric).orElse(null);
        if (clone == null) {
            return true;
        }
        String mask = clone.nick() + "!" + clone.ident() + "@" + clone.host();
        for (String ban : channel.modeParameters().getOrDefault('b', List.of())) {
            if (GlineStore.glob(ban).matcher(mask).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Joins a normal clone to the channel; returns an error text, or null on success. */
    private String join(ServiceContext context, String name, long now) {
        if (name.isEmpty() || name.charAt(0) != '#') {
            return "Clone could not join channel (error code 2)!";
        }
        if (name.indexOf(',') >= 0 || name.indexOf(' ') >= 0) {
            return "Clone could not join channel (error code 3)!";
        }
        P10Channel channel = context.networkState().channel(name).orElse(null);
        if (channel == null) {
            return "Not joining empty channel, check you entered the correct channel name.";
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            Slot slot = select(context, false);
            if (slot == null) {
                return "Clone could not join channel (error code 6)!";
            }
            if (channel.memberNumerics().contains(slot.numeric) || banned(context, slot, channel)) {
                continue;
            }
            context.joinChannelAs(slot.numeric, channel.name());
            slot.remaining--;
            slot.sitting++;
            visits.add(new Visit(channel.name(), slot, now + partTime));
            rebuildPresence();
            return null;
        }
        return "Clone could not join channel (error code 7)!";
    }

    private void partDue(ServiceContext context, long now) {
        boolean changed = false;
        for (Visit visit : new ArrayList<>(visits)) {
            if (visit.rejoinAt != 0 || now < visit.partAt) {
                continue;
            }
            leave(context, visit);
            changed = true;
        }
        if (changed) {
            rebuildPresence();
        }
    }

    private void leave(ServiceContext context, Visit visit) {
        if (visit.slot.numeric != null && context.networkState().channel(visit.channel)
                .filter(channel -> channel.memberNumerics().contains(visit.slot.numeric)).isPresent()) {
            try {
                context.partChannelAs(visit.slot.numeric, visit.channel, "");
            } catch (RuntimeException ex) {
                // The client is already gone.
            }
        }
        visit.slot.sitting = Math.max(0, visit.slot.sitting - 1);
        visits.remove(visit);
    }

    private void rejoinDue(ServiceContext context, long now) {
        boolean changed = false;
        for (Visit visit : new ArrayList<>(visits)) {
            if (visit.rejoinAt == 0 || now < visit.rejoinAt) {
                continue;
            }
            P10Channel channel = context.networkState().channel(visit.channel).orElse(null);
            if (channel == null || visit.kicks > MAX_KICK_REJOINS || banned(context, visit.slot, channel)) {
                visit.slot.sitting = Math.max(0, visit.slot.sitting - 1);
                visits.remove(visit);
            } else {
                visit.rejoinAt = 0;
                context.joinChannelAs(visit.slot.numeric, channel.name());
            }
            changed = true;
        }
        if (changed) {
            rebuildPresence();
        }
    }

    private void schedule(ServiceContext context, long now) {
        if (!filled) {
            if (now >= nextFill) {
                fill(context, now);
            }
            return;
        }
        if (now < nextJoin) {
            return;
        }
        if (joinIndex >= channelList.size()) {
            fill(context, now);
            return;
        }
        join(context, channelList.get(joinIndex++), now);
        nextJoin = now + joinInterval;
    }

    /** Recomputes the channels to scan: the configured ones first, then the largest open channels. */
    private void fill(ServiceContext context, long now) {
        filled = true;
        TrojanScanStore.Rules current = rules;
        Set<String> seen = new HashSet<>();
        List<String> wanted = new ArrayList<>();
        for (TrojanScanStore.DbChannel channel : current.channels()) {
            if (channel.exempt()) {
                seen.add(channel.name().toLowerCase(Locale.ROOT));
            }
        }
        for (TrojanScanStore.DbChannel channel : current.channels()) {
            if (!channel.exempt() && seen.add(channel.name().toLowerCase(Locale.ROOT))) {
                wanted.add(channel.name());
            }
        }
        List<P10Channel> open = new ArrayList<>();
        for (P10Channel channel : context.networkState().channels()) {
            if (channel.memberNumerics().size() >= minChanSize && !channel.modes().contains('k')
                    && !channel.modes().contains('i') && !channel.modes().contains('r')
                    && !seen.contains(channel.name().toLowerCase(Locale.ROOT))) {
                open.add(channel);
            }
        }
        open.sort((first, second) -> second.memberNumerics().size() - first.memberNumerics().size());
        for (P10Channel channel : open) {
            if (seen.add(channel.name().toLowerCase(Locale.ROOT))) {
                wanted.add(channel.name());
            }
        }
        channelList = List.copyOf(wanted.subList(0, Math.min(wanted.size(), maxChans)));
        updateWatchers(context);
        joinIndex = 0;
        if (channelList.isEmpty()) {
            joinInterval = 60;
            nextJoin = now + 60;
            if (reportedEmpty.add("empty")) {
                report(context, "d: just escaped a divide by zero error (no activechans!), rescheduling in 60 seconds");
            }
        } else {
            reportedEmpty.clear();
            joinInterval = Math.max(1, cycleTime / channelList.size());
            nextJoin = now + joinInterval;
        }
    }

    /** Keeps one long-term watch clone in every scanned channel. */
    private void updateWatchers(ServiceContext context) {
        Set<String> wanted = new HashSet<>();
        channelList.forEach(name -> wanted.add(name.toLowerCase(Locale.ROOT)));
        for (Map.Entry<String, Slot> entry : new ArrayList<>(watched.entrySet())) {
            if (!wanted.contains(entry.getKey())) {
                Slot slot = entry.getValue();
                watched.remove(entry.getKey());
                if (slot.numeric != null) {
                    try {
                        context.partChannelAs(slot.numeric, entry.getKey(), "");
                    } catch (RuntimeException ex) {
                        // Not on the channel any more.
                    }
                }
            }
        }
        for (String name : channelList) {
            String key = name.toLowerCase(Locale.ROOT);
            Slot current = watched.get(key);
            P10Channel channel = context.networkState().channel(name).orElse(null);
            if (channel == null) {
                continue;
            }
            if (current != null && current.numeric != null && channel.memberNumerics().contains(current.numeric)) {
                continue;
            }
            watched.remove(key);
            for (int attempt = 0; attempt < 10; attempt++) {
                Slot slot = select(context, true);
                if (slot == null) {
                    break;
                }
                if (!channel.memberNumerics().contains(slot.numeric) && !banned(context, slot, channel)) {
                    context.joinChannelAs(slot.numeric, channel.name());
                    watched.put(key, slot);
                    break;
                }
            }
        }
        rebuildPresence();
    }

    private void maintenance(ServiceContext context, long now) {
        if (now >= nextSettings) {
            nextSettings = now + SETTINGS_INTERVAL;
            Map<String, String> settings = store.settings();
            versionReply = settings.getOrDefault("versionreply", TrojanScanStore.DEFAULT_VERSION_REPLY);
            if ("1".equals(settings.get("rehash"))) {
                report(context, "n: rehash initiated by website. . .");
                reload();
            }
        }
        if (now >= nextPurge) {
            nextPurge = now + PURGE_INTERVAL;
            store.purgeUnknown(now - unknownLogDays * 86400);
        }
    }

    // ----------------------------------------------------------------- commands

    @Override
    public synchronized void onMessage(ServiceContext context, String sourceNumeric, String sourceNick,
            String message) {
        P10User sender = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        String text = message.trim();
        if (sender == null || text.isEmpty()) {
            return;
        }
        if (isVersionRequest(text)) {
            context.notice(sourceNumeric, "\u0001VERSION Trojanscan (or Tigger) JServ module version " + VERSION
                    + ", ported from the Newserv module by Chris Porter (slug).\u0001");
            return;
        }
        String[] words = text.split("\\s+", 2);
        Command command = COMMANDS.stream().filter(candidate -> candidate.name().equalsIgnoreCase(words[0]))
                .findFirst().orElse(null);
        if (command == null) {
            reply(context, sender, "Unknown command.");
            return;
        }
        if ((command.acl() & OPER) != 0 && !sender.modes().contains('o')) {
            reply(context, sender, "You need to be opered to use this command.");
            return;
        }
        if ((command.acl() & UNAUTHED) == 0 && !allowed(context, sender, command)) {
            return;
        }
        String[] args = split(words.length > 1 ? words[1] : "", command.maxParams());
        try {
            execute(context, sender, command, args);
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "TrojanScan command " + command.name() + " failed", ex);
            reply(context, sender, "The command failed.");
        }
    }

    private boolean allowed(ServiceContext context, P10User sender, Command command) {
        if (sender.accountName().isBlank()) {
            reply(context, sender, "You must be authed with the network to access this command!");
            return false;
        }
        int level = store.userLevel(sender.accountName());
        if (level == -1) {
            reply(context, sender, "You do not have an account.");
            return false;
        }
        int acl = command.acl();
        boolean denied = ((acl & DEVELOPER) != 0 && !isDeveloper(level))
                || ((acl & TEAMLEADER) != 0 && !leastTeamLeader(level))
                || ((acl & STAFF) != 0 && !leastStaff(level))
                || ((acl & CAT) != 0 && (level & TrojanScanStore.CAT) == 0)
                || ((acl & WEBSITE) != 0 && !leastWebsite(level));
        if (denied) {
            reply(context, sender, "Access denied.");
        }
        return !denied;
    }

    private boolean permitted(ServiceContext context, P10User actor, Command command) {
        if ((command.acl() & OPER) != 0 && !actor.modes().contains('o')) {
            return false;
        }
        if ((command.acl() & UNAUTHED) != 0) {
            return true;
        }
        if (actor.accountName().isBlank()) {
            return false;
        }
        int level = store.userLevel(actor.accountName());
        if (level == -1) {
            return false;
        }
        int acl = command.acl();
        return ((acl & DEVELOPER) == 0 || isDeveloper(level))
                && ((acl & TEAMLEADER) == 0 || leastTeamLeader(level))
                && ((acl & STAFF) == 0 || leastStaff(level))
                && ((acl & CAT) == 0 || (level & TrojanScanStore.CAT) != 0)
                && ((acl & WEBSITE) == 0 || leastWebsite(level));
    }

    private static boolean isDeveloper(int level) {
        return (level & TrojanScanStore.DEVELOPER) != 0;
    }

    private static boolean leastTeamLeader(int level) {
        return (level & (TrojanScanStore.TEAMLEADER | TrojanScanStore.DEVELOPER)) != 0;
    }

    private static boolean leastStaff(int level) {
        return (level & (TrojanScanStore.STAFF | TrojanScanStore.TEAMLEADER | TrojanScanStore.DEVELOPER)) != 0;
    }

    private static boolean leastWebsite(int level) {
        return (level & (TrojanScanStore.WEBSITE | TrojanScanStore.DEVELOPER)) != 0;
    }

    private static String flags(int level) {
        return (isDeveloper(level) ? "d" : "") + ((level & TrojanScanStore.TEAMLEADER) != 0 ? "t" : "")
                + ((level & TrojanScanStore.STAFF) != 0 ? "s" : "")
                + ((level & TrojanScanStore.WEBSITE) != 0 ? "w" : "")
                + ((level & TrojanScanStore.CAT) != 0 ? "c" : "");
    }

    /** Splits into at most maxParams words; the last one keeps the rest of the line. */
    private static String[] split(String text, int maxParams) {
        if (maxParams <= 0 || text.isBlank()) {
            return new String[0];
        }
        return text.trim().split("\\s+", maxParams);
    }

    private void reply(ServiceContext context, P10User target, String text) {
        context.notice(target.numeric(), text);
    }

    private void log(P10User actor, String act, String description) {
        store.log(actor.accountName().isBlank() ? 0 : store.userId(actor.accountName()), act, description);
    }

    private void execute(ServiceContext context, P10User actor, Command command, String[] args) {
        switch (command.name()) {
            case "showcommands" -> showCommands(context, actor);
            case "help" -> help(context, actor, args);
            case "hello" -> hello(context, actor, args);
            case "join" -> joinCommand(context, actor, args);
            case "chanlist" -> chanList(context, actor);
            case "whois" -> whois(context, actor, args);
            case "changelev" -> changeLevel(context, actor, args);
            case "deluser" -> deleteUser(context, actor, args);
            case "mew" -> mew(context, actor, args);
            case "status" -> status(context, actor);
            case "listusers" -> listUsers(context, actor);
            case "rehash" -> {
                versionReply = store.settings().getOrDefault("versionreply", TrojanScanStore.DEFAULT_VERSION_REPLY);
                reload();
                log(actor, "rehash", "");
                reply(context, actor, "Done.");
            }
            case "cat" -> cat(context, actor, args);
            case "reschedule" -> {
                log(actor, "reschedule", "");
                if (swarmCreated) {
                    fill(context, now());
                }
                reply(context, actor, "Rescheduled.");
            }
            default -> manage(context, actor, command, args);
        }
    }

    private void showCommands(ServiceContext context, P10User actor) {
        reply(context, actor, "The following commands are registered at present:");
        for (Command command : COMMANDS.stream()
                .filter(candidate -> permitted(context, actor, candidate))
                .sorted((first, second) -> first.name().compareToIgnoreCase(second.name())).toList()) {
            String level = (command.acl() & STAFF) != 0 ? " (+s)" : (command.acl() & DEVELOPER) != 0 ? " (+d)"
                    : (command.acl() & TEAMLEADER) != 0 ? " (+t)" : (command.acl() & CAT) != 0 ? " (+c)"
                    : (command.acl() & WEBSITE) != 0 ? " (+w)" : "";
            reply(context, actor, command.name() + level);
        }
        reply(context, actor, "End of list.");
    }

    private void help(ServiceContext context, P10User actor, String[] args) {
        if (args.length == 0) {
            reply(context, actor, "Not enough parameters.");
            return;
        }
        Command command = COMMANDS.stream().filter(candidate -> candidate.name().equalsIgnoreCase(args[0]))
                .findFirst().orElse(null);
        if (command == null || !permitted(context, actor, command)) {
            reply(context, actor, "Command not found.");
            return;
        }
        command.help().forEach(line -> reply(context, actor, line));
    }

    private void hello(ServiceContext context, P10User actor, String[] args) {
        P10User target = actor;
        if (args.length > 0) {
            target = context.networkState().userByNick(args[0]).orElse(null);
            if (target == null) {
                reply(context, actor, "That nickname is not on the network.");
                return;
            }
            if (target.accountName().isBlank()) {
                reply(context, actor, "That user is not authed with the network.");
                return;
            }
        } else if (actor.accountName().isBlank()) {
            reply(context, actor, "You are not authed with the network, auth before creating your user.");
            return;
        }
        String account = target.accountName();
        if (store.userLevel(account) != -1) {
            reply(context, actor, "Authname (" + account + ") is already on file.");
            return;
        }
        log(actor, "hello", account);
        int level = store.noUsers() ? TrojanScanStore.DEVELOPER | TrojanScanStore.STAFF | TrojanScanStore.WEBSITE
                | TrojanScanStore.CAT : 0;
        store.addUser(account, level);
        reply(context, actor, "Account added to database, account " + account
                + (level > 0 ? " (first user so developer access)." : "."));
    }

    private void joinCommand(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            reply(context, actor, "Not enough paramaters");
            return;
        }
        if (!swarmCreated) {
            reply(context, actor, "My swarm is currently empty.");
            return;
        }
        String error = join(context, args[0], now());
        if (error != null) {
            reply(context, actor, error);
            return;
        }
        log(actor, "join", args[0]);
        reply(context, actor, "Clone has joined channel.");
        if (!actor.modes().contains('o')) {
            report(context, "n: join: " + args[0] + " (" + actor.nick() + "/" + actor.accountName() + ")");
        }
    }

    private void chanList(ServiceContext context, P10User actor) {
        reply(context, actor, "Channel list (" + channelList.size() + " total):");
        StringBuilder line = new StringBuilder();
        for (String channel : channelList) {
            if (line.length() + channel.length() + 1 > 380) {
                reply(context, actor, line.toString());
                line.setLength(0);
            }
            line.append(channel).append(' ');
        }
        if (line.length() > 0) {
            reply(context, actor, line.toString());
        }
        reply(context, actor, "Done.");
    }

    /** The account named by "#account" or by an authed nickname; null after telling the actor why not. */
    private String accountOf(ServiceContext context, P10User actor, String argument) {
        if (argument.startsWith("#")) {
            return argument.substring(1);
        }
        P10User user = context.networkState().userByNick(argument).orElse(null);
        if (user == null) {
            reply(context, actor, "That nickname is not on the network.");
            return null;
        }
        if (user.accountName().isBlank()) {
            reply(context, actor, "That user is not authed with the network.");
            return null;
        }
        return user.accountName();
    }

    private void whois(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            reply(context, actor, "Not enough parameters.");
            return;
        }
        if (!args[0].startsWith("#")) {
            P10User user = context.networkState().userByNick(args[0]).orElse(null);
            if (user == null) {
                reply(context, actor, "That nickname is not on the network.");
                return;
            }
            if (byNumeric.containsKey(user.numeric())) {
                reply(context, actor, "Nickname   : " + user.nick());
                reply(context, actor, "Swarm      : yes");
                return;
            }
            if (user.accountName().isBlank()) {
                reply(context, actor, "User is not authed.");
                return;
            }
        }
        String account = accountOf(context, actor, args[0]);
        if (account == null) {
            return;
        }
        int level = store.userLevel(account);
        if (level == -1) {
            reply(context, actor, "User does not exist.");
        } else {
            reply(context, actor, "Authname   : " + account);
            reply(context, actor, "Flags      : +" + flags(level));
        }
    }

    private void changeLevel(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 2) {
            reply(context, actor, "Not enough parameters.");
            return;
        }
        int own = store.userLevel(actor.accountName());
        if (own == -1) {
            reply(context, actor, "You do not have an account.");
            return;
        }
        String account = accountOf(context, actor, args[0]);
        if (account == null) {
            return;
        }
        int level = store.userLevel(account);
        if (level == -1) {
            reply(context, actor, "User does not exist.");
            return;
        }
        boolean self = actor.accountName().equalsIgnoreCase(account);
        boolean add = true;
        int changed = level;
        for (char flag : args[1].toCharArray()) {
            if (flag == '+' || flag == '-') {
                add = flag == '+';
                continue;
            }
            int bit;
            boolean allowed;
            switch (flag) {
                case 'd' -> {
                    bit = TrojanScanStore.DEVELOPER;
                    allowed = isDeveloper(own);
                }
                case 't' -> {
                    bit = TrojanScanStore.TEAMLEADER;
                    allowed = isDeveloper(own);
                }
                case 's' -> {
                    bit = TrojanScanStore.STAFF;
                    allowed = leastTeamLeader(own);
                }
                case 'w' -> {
                    bit = TrojanScanStore.WEBSITE;
                    allowed = isDeveloper(own);
                }
                case 'c' -> {
                    bit = TrojanScanStore.CAT;
                    allowed = isDeveloper(own);
                }
                default -> {
                    reply(context, actor, "Unknown mode: " + (add ? '+' : '-') + flag + ".");
                    return;
                }
            }
            if (!allowed && !(self && !add)) {
                reply(context, actor, "You have insufficient privilidges to add/remove one or more flags specified.");
                return;
            }
            changed = add ? changed | bit : changed & ~bit;
        }
        log(actor, "changelev", account + " " + args[1]);
        store.setUserLevel(account, changed);
        reply(context, actor, "Flags changed.");
    }

    private void deleteUser(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            reply(context, actor, "Not enough parameters.");
            return;
        }
        String account = accountOf(context, actor, args[0]);
        if (account == null) {
            return;
        }
        int own = store.userLevel(actor.accountName());
        int level = store.userLevel(account);
        if (level == -1) {
            reply(context, actor, "Auth " + account + " does not exist.");
            return;
        }
        if (!isDeveloper(own) && leastTeamLeader(level)) {
            reply(context, actor, "Your cannot delete " + account + " as his/her flags equal or surpass your own.");
            return;
        }
        log(actor, "deluser", account);
        store.deleteUser(account);
        reply(context, actor, "User deleted.");
    }

    /** Resolves a channel or nickname argument to the message target, or null after telling the actor. */
    private String messageTarget(ServiceContext context, P10User actor, String argument) {
        if (argument.startsWith("#")) {
            P10Channel channel = context.networkState().channel(argument).orElse(null);
            if (channel == null) {
                reply(context, actor, "Channel not found.");
                return null;
            }
            return channel.name();
        }
        P10User user = context.networkState().userByNick(argument).orElse(null);
        if (user == null) {
            reply(context, actor, "Nickname is not present on the network.");
            return null;
        }
        return user.numeric();
    }

    private void say(ServiceContext context, String target, String text) {
        context.sendRaw(context.serviceNumeric() + " P " + target + " :" + text);
    }

    private void mew(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 2) {
            reply(context, actor, "Not enough paramaters.");
            return;
        }
        String target = messageTarget(context, actor, args[0]);
        if (target == null) {
            return;
        }
        log(actor, "mew", args[0] + " " + args[1]);
        say(context, target, "\u0001ACTION mews hopefully at " + args[1] + "\u0001");
        reply(context, actor, "Mewed at " + args[1] + " at " + args[0] + ".");
        if (!actor.modes().contains('o')) {
            report(context, "n: mew: " + args[1] + " " + args[0] + " (" + actor.nick() + "/" + actor.accountName()
                    + ")");
        }
    }

    private void cat(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            reply(context, actor, "Not enough paramaters.");
            return;
        }
        String target = messageTarget(context, actor, args[0]);
        if (target == null) {
            return;
        }
        List<String> lines = catLines();
        if (lines == null) {
            reply(context, actor, "Unable to open cat!");
            return;
        }
        log(actor, "cat", args[0]);
        for (String line : lines.subList(0, Math.min(lines.size(), MAX_CAT_LINES))) {
            say(context, target, line.isEmpty() ? " " : line);
        }
        reply(context, actor, "Spammed cat at " + args[0] + ".");
    }

    private List<String> catLines() {
        try {
            if (!catFile.isEmpty()) {
                return Files.readAllLines(Path.of(catFile), StandardCharsets.UTF_8);
            }
            try (InputStream input = TrojanScanService.class.getResourceAsStream("/trojanscan-cat.txt")) {
                if (input == null) {
                    return null;
                }
                BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                return reader.lines().map(line -> line.replaceAll("\\p{Cntrl}", " ")).toList();
            }
        } catch (IOException ex) {
            return null;
        }
    }

    private void status(ServiceContext context, P10User actor) {
        log(actor, "status", "");
        reply(context, actor, "Channels in schedule: " + channelList.size());
        reply(context, actor, "Channels in database: " + rules.channels().size());
        reply(context, actor, "Phrases: " + rules.phrases().size());
        reply(context, actor, "Worms: " + rules.worms().size());
        reply(context, actor, "Detections: " + detections);
        reply(context, actor, "Glines: " + glinesSet);
        reply(context, actor, "Cycletime: " + cycleTime);
        reply(context, actor, "Clones: " + (normalSlots.size() + watchSlots.size()));
    }

    private void listUsers(ServiceContext context, P10User actor) {
        log(actor, "listusers", "");
        reply(context, actor, "User list:");
        for (TrojanScanStore.UserRow user : store.users()) {
            reply(context, actor, user.authname() + " +" + flags(user.level()));
        }
        reply(context, actor, "Done.");
    }

    // ------------------------------------------------------ database management

    private void manage(ServiceContext context, P10User actor, Command command, String[] args) {
        if (args.length < minimumArguments(command.name())) {
            reply(context, actor, "Not enough parameters.");
            return;
        }
        switch (command.name()) {
            case "worms" -> {
                for (TrojanScanStore.Worm worm : rules.worms().values().stream()
                        .sorted((first, second) -> first.id() - second.id()).toList()) {
                    reply(context, actor, "#" + worm.id() + " " + worm.name() + " - "
                            + (worm.monitor() ? "monitor" : worm.glineHost() ? "gline *@host" : "gline user@host")
                            + (worm.hasData() ? "" : ", no removal data") + (worm.hitPriv() ? ", private" : "")
                            + (worm.hitChans() ? ", channels" : "") + (worm.epidemic() ? ", epidemic" : ""));
                }
                reply(context, actor, "Done.");
            }
            case "phrases" -> {
                int worm = args.length > 0 ? parseId(args[0]) : 0;
                if (worm < 0) {
                    reply(context, actor, "Invalid worm id.");
                    return;
                }
                store.describePhrases(worm).forEach(line -> reply(context, actor, line));
                reply(context, actor, "Done.");
            }
            case "addworm" -> {
                int id = store.addWorm(args[0]);
                log(actor, "addworm", args[0]);
                reload();
                reply(context, actor, id > 0 ? "Worm " + id + " added." : "The worm could not be added.");
            }
            case "setworm" -> setWorm(context, actor, args);
            case "delworm" -> {
                int id = parseId(args[0]);
                boolean done = id > 0 && store.deleteWorm(id);
                if (done) {
                    log(actor, "delworm", args[0]);
                    reload();
                }
                reply(context, actor, done ? "Worm deleted." : "No such worm.");
            }
            case "addphrase" -> addPhrase(context, actor, args);
            case "delphrase" -> {
                int id = parseId(args[0]);
                boolean done = id > 0 && store.deletePhrase(id);
                if (done) {
                    log(actor, "delphrase", args[0]);
                    reload();
                }
                reply(context, actor, done ? "Phrase deleted." : "No such phrase.");
            }
            case "addchan" -> {
                String channel = args[0];
                if (!channel.startsWith("#") || channel.length() > 64 || channel.chars()
                        .anyMatch(c -> c == ',' || c == ' ' || Character.isISOControl(c))) {
                    reply(context, actor, "Invalid channel name.");
                    return;
                }
                boolean exempt = args.length > 1 && args[1].equalsIgnoreCase("exempt");
                store.addChannel(channel, exempt);
                log(actor, "addchan", channel + (exempt ? " exempt" : ""));
                reload();
                reply(context, actor, "Channel " + channel + (exempt ? " is now exempt." : " added."));
            }
            default -> {
                boolean done = store.deleteChannel(args[0]);
                if (done) {
                    log(actor, "delchan", args[0]);
                    reload();
                }
                reply(context, actor, done ? "Channel removed." : "No such channel.");
            }
        }
    }

    private static int minimumArguments(String command) {
        return switch (command) {
            case "worms", "phrases" -> 0;
            case "setworm" -> 3;
            case "addphrase" -> 2;
            default -> 1;
        };
    }

    private static int parseId(String text) {
        try {
            int id = Integer.parseInt(text.trim());
            return id >= 0 ? id : -1;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private void setWorm(ServiceContext context, P10User actor, String[] args) {
        int id = parseId(args[0]);
        if (id <= 0 || !rules.worms().containsKey(id)) {
            reply(context, actor, "No such worm.");
            return;
        }
        String option = args[1].toLowerCase(Locale.ROOT);
        String value = args[2];
        boolean done;
        switch (option) {
            case "name" -> done = store.updateWorm(id, "wormname", value);
            case "data" -> done = store.updateWorm(id, "data", value);
            case "gline" -> {
                int type = switch (value.toLowerCase(Locale.ROOT)) {
                    case "user" -> 0;
                    case "host" -> 1;
                    case "monitor" -> 2;
                    default -> -1;
                };
                done = type >= 0 && store.updateWorm(id, "glinetype", type);
            }
            case "priv", "chans", "epidemic" -> {
                if (!value.equals("0") && !value.equals("1")) {
                    reply(context, actor, "The value must be 0 or 1.");
                    return;
                }
                done = store.updateWorm(id, option.equals("priv") ? "hitmsgs" : option.equals("chans")
                        ? "hitchans" : "epidemic", Integer.parseInt(value));
            }
            default -> {
                reply(context, actor, "Unknown option.");
                return;
            }
        }
        if (done) {
            log(actor, "setworm", String.join(" ", args));
            reload();
        }
        reply(context, actor, done ? "Worm changed." : "The worm could not be changed.");
    }

    private void addPhrase(ServiceContext context, P10User actor, String[] args) {
        int worm = parseId(args[0]);
        if (worm <= 0 || !rules.worms().containsKey(worm)) {
            reply(context, actor, "No such worm.");
            return;
        }
        try {
            com.google.re2j.Pattern.compile(args[1], com.google.re2j.Pattern.CASE_INSENSITIVE);
        } catch (RuntimeException ex) {
            reply(context, actor, "Invalid regular expression: " + ex.getMessage().replaceAll("\\p{Cntrl}", " "));
            return;
        }
        int id = store.addPhrase(worm, args[1]);
        log(actor, "addphrase", args[0] + " " + args[1]);
        reload();
        reply(context, actor, id > 0 ? "Phrase " + id + " added." : "The phrase could not be added.");
    }
}
