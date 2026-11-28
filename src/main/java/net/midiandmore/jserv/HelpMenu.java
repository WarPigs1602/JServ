package net.midiandmore.jserv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class HelpMenu {
    static final class Entry {
        private final String title;
        private final Entry parent;
        private final List<String> text = new ArrayList<>();
        private final List<Entry> children = new ArrayList<>();

        private Entry(String title, Entry parent) {
            this.title = title;
            this.parent = parent;
        }

        String title() {
            return title;
        }

        Entry parent() {
            return parent;
        }

        List<String> text() {
            return List.copyOf(text);
        }

        List<Entry> children() {
            return List.copyOf(children);
        }
    }

    private static final long MAX_FILE_BYTES = 1_000_000;
    private static final int MAX_ENTRIES = 2_000;
    private static final int MAX_DEPTH = 32;

    private final Entry root = new Entry("", null);
    private final Map<String, Entry> aliases;
    private int entryCount;

    private HelpMenu(List<String> lines) {
        aliases = Collections.unmodifiableMap(parse(lines));
        if (root.children.isEmpty()) {
            throw new IllegalArgumentException("HelpServ help menu must contain at least one entry");
        }
    }

    static HelpMenu load(String fileName) {
        Path path = Path.of(fileName);
        try {
            if (Files.size(path) > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("HelpServ help file exceeds 1 MB");
            }
            return new HelpMenu(Files.readAllLines(path, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read HelpServ help file " + path, ex);
        }
    }

    static HelpMenu parseText(String content) {
        if (content.length() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("HelpServ help menu exceeds 1 MB");
        }
        return new HelpMenu(content.lines().toList());
    }

    Entry root() {
        return root;
    }

    Entry alias(String value) {
        return aliases.get(key(value));
    }

    List<String> aliases() {
        return aliases.keySet().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    List<Entry> search(String query) {
        List<Entry> matches = new ArrayList<>();
        collect(root, query.toLowerCase(Locale.ROOT), matches);
        return List.copyOf(matches);
    }

    private Map<String, Entry> parse(List<String> lines) {
        Map<String, Entry> aliasEntries = new HashMap<>();
        Map<Integer, Entry> entriesByDepth = new HashMap<>();
        Entry mostRecent = root;
        for (int lineNumber = 0; lineNumber < lines.size(); lineNumber++) {
            String line = lines.get(lineNumber);
            if (line.length() > 500 || line.chars().anyMatch(
                    character -> Character.isISOControl(character) && character != '\t')) {
                throw invalidLine(lineNumber, "invalid line content");
            }
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            ParsedLine parsed = parseLine(line);
            if (parsed.depth() > MAX_DEPTH) {
                throw invalidLine(lineNumber, "menu nesting exceeds 32 levels");
            }
            String value = parsed.value().trim();
            if (value.isEmpty()) {
                throw invalidLine(lineNumber, "empty menu item");
            }
            switch (parsed.type()) {
                case ITEM -> {
                    if (entryCount >= MAX_ENTRIES) {
                        throw invalidLine(lineNumber, "menu contains too many entries");
                    }
                    Entry parent = parsed.depth() == 0 ? root : entriesByDepth.get(parsed.depth() - 1);
                    if (parent == null) {
                        throw invalidLine(lineNumber, "menu indentation skips a level");
                    }
                    Entry entry = new Entry(value, parent);
                    parent.children.add(entry);
                    entriesByDepth.keySet().removeIf(depth -> depth >= parsed.depth());
                    entriesByDepth.put(parsed.depth(), entry);
                    mostRecent = entry;
                    entryCount++;
                }
                case TEXT -> {
                    Entry owner = ownerForText(entriesByDepth, parsed.depth(), mostRecent);
                    owner.text.add(value);
                }
                case ALIAS -> {
                    Entry owner = ownerForText(entriesByDepth, parsed.depth(), mostRecent);
                    String alias = key(value);
                    if (alias.isBlank() || aliasEntries.putIfAbsent(alias, owner) != null) {
                        throw invalidLine(lineNumber, "empty or duplicate alias");
                    }
                }
            }
        }
        return aliasEntries;
    }

    private static Entry ownerForText(Map<Integer, Entry> entriesByDepth, int depth, Entry mostRecent) {
        Entry owner = entriesByDepth.get(depth - 1);
        if (owner == null && depth == 0) {
            owner = mostRecent;
        }
        if (owner == null) {
            owner = mostRecent;
        }
        return owner;
    }

    private static ParsedLine parseLine(String line) {
        if (line.length() >= 3 && Character.isDigit(line.charAt(0)) && Character.isDigit(line.charAt(1))
                && (line.charAt(2) == '*' || line.charAt(2) == '$')) {
            int depth = Integer.parseInt(line.substring(0, 2));
            return new ParsedLine(depth, line.charAt(2) == '*' ? LineType.TEXT : LineType.ALIAS,
                    line.substring(3));
        }
        int depth = 0;
        while (depth < line.length() && (line.charAt(depth) == ' ' || line.charAt(depth) == '\t')) {
            depth += line.charAt(depth) == '\t' ? 4 : 1;
        }
        int offset = 0;
        while (offset < line.length() && (line.charAt(offset) == ' ' || line.charAt(offset) == '\t')) {
            offset++;
        }
        if (offset < line.length() && (line.charAt(offset) == '*' || line.charAt(offset) == '$')) {
            LineType type = line.charAt(offset) == '*' ? LineType.TEXT : LineType.ALIAS;
            return new ParsedLine(depth, type, line.substring(offset + 1));
        }
        return new ParsedLine(depth, LineType.ITEM, line.substring(offset));
    }

    private static void collect(Entry parent, String query, List<Entry> matches) {
        for (Entry entry : parent.children) {
            if (entry.title.toLowerCase(Locale.ROOT).contains(query)
                    || entry.text.stream().anyMatch(text -> text.toLowerCase(Locale.ROOT).contains(query))) {
                matches.add(entry);
            }
            collect(entry, query, matches);
        }
    }

    private static IllegalArgumentException invalidLine(int index, String reason) {
        return new IllegalArgumentException("Invalid HelpServ help file at line " + (index + 1) + ": " + reason);
    }

    private static String key(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private enum LineType {
        ITEM,
        TEXT,
        ALIAS
    }

    private record ParsedLine(int depth, LineType type, String value) {
    }
}
