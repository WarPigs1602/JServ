package net.midiandmore.jserv;

import com.google.re2j.Pattern;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Small S-expression filter language for users, modelled on the newserv newsearch nicksearch syntax,
 * for example {@code (and (host *.example.com) (not (authname)))}.
 */
final class NickSearch {
    static final class ParseException extends Exception {
        ParseException(String message) {
            super(message);
        }
    }

    private record Env(P10User user, P10NetworkState state, long now) {
    }

    private interface Node {
        Object eval(Env env);
    }

    private record Term(String name, List<Object> arguments) {
    }

    private static final int MAX_LENGTH = 512;
    private static final int MAX_DEPTH = 20;

    private final Node root;
    private final String text;

    private NickSearch(String text, Node root) {
        this.text = text;
        this.root = root;
    }

    String text() {
        return text;
    }

    static NickSearch parse(String text) throws ParseException {
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH) {
            throw new ParseException("The search term must be between 1 and " + MAX_LENGTH + " characters");
        }
        Parser parser = new Parser(trimmed);
        Object parsed = parser.parseTerm(0);
        parser.skipSpace();
        if (!parser.atEnd()) {
            throw new ParseException("Unexpected text at position " + parser.position);
        }
        if (!(parsed instanceof Term)) {
            throw new ParseException("The search term must be a function call such as (host *.example.com)");
        }
        return new NickSearch(trimmed, compile(parsed));
    }

    boolean matches(P10User user, P10NetworkState state) {
        return truth(root.eval(new Env(user, state, Instant.now().getEpochSecond())));
    }

    // ------------------------------------------------------------------ parsing

    private static final class Parser {
        private final String input;
        private int position;

        private Parser(String input) {
            this.input = input;
        }

        private boolean atEnd() {
            return position >= input.length();
        }

        private void skipSpace() {
            while (!atEnd() && Character.isWhitespace(input.charAt(position))) {
                position++;
            }
        }

        /** A term is either a parenthesised function call or a literal string. */
        private Object parseTerm(int depth) throws ParseException {
            skipSpace();
            if (atEnd()) {
                throw new ParseException("Unexpected end of the search term");
            }
            char current = input.charAt(position);
            if (current == '(') {
                if (depth >= MAX_DEPTH) {
                    throw new ParseException("The search term is nested too deeply");
                }
                position++;
                skipSpace();
                String name = literal();
                if (name.isEmpty()) {
                    throw new ParseException("Missing function name at position " + position);
                }
                List<Object> arguments = new ArrayList<>();
                while (true) {
                    skipSpace();
                    if (atEnd()) {
                        throw new ParseException("Missing closing parenthesis");
                    }
                    if (input.charAt(position) == ')') {
                        position++;
                        return new Term(name.toLowerCase(Locale.ROOT), arguments);
                    }
                    arguments.add(parseTerm(depth + 1));
                }
            }
            if (current == ')') {
                throw new ParseException("Unexpected closing parenthesis at position " + position);
            }
            return literal();
        }

        private String literal() throws ParseException {
            StringBuilder value = new StringBuilder();
            if (!atEnd() && input.charAt(position) == '"') {
                position++;
                while (!atEnd() && input.charAt(position) != '"') {
                    char current = input.charAt(position++);
                    if (current == '\\' && !atEnd()) {
                        current = input.charAt(position++);
                    }
                    value.append(current);
                }
                if (atEnd()) {
                    throw new ParseException("Unterminated string");
                }
                position++;
                return value.toString();
            }
            while (!atEnd() && !Character.isWhitespace(input.charAt(position))
                    && input.charAt(position) != '(' && input.charAt(position) != ')') {
                value.append(input.charAt(position++));
            }
            return value.toString();
        }
    }

    // --------------------------------------------------------------- compilation

    private static Node compile(Object parsed) throws ParseException {
        if (parsed instanceof String literal) {
            return env -> literal;
        }
        Term term = (Term) parsed;
        List<Node> arguments = new ArrayList<>();
        for (Object argument : term.arguments()) {
            arguments.add(compile(argument));
        }
        int count = arguments.size();
        switch (term.name()) {
            case "and" -> {
                require(term, count >= 1);
                return env -> arguments.stream().allMatch(node -> truth(node.eval(env)));
            }
            case "or" -> {
                require(term, count >= 1);
                return env -> arguments.stream().anyMatch(node -> truth(node.eval(env)));
            }
            case "not" -> {
                require(term, count == 1);
                return env -> !truth(arguments.get(0).eval(env));
            }
            case "match" -> {
                require(term, count == 2);
                return env -> GlineStore.glob(text(arguments.get(1).eval(env)))
                        .matcher(text(arguments.get(0).eval(env))).matches();
            }
            case "regex" -> {
                require(term, count == 2);
                return regex(term, arguments);
            }
            case "eq" -> {
                require(term, count == 2);
                return env -> same(arguments.get(0).eval(env), arguments.get(1).eval(env));
            }
            case "lt" -> {
                require(term, count == 2);
                return env -> number(arguments.get(0).eval(env)) < number(arguments.get(1).eval(env));
            }
            case "gt" -> {
                require(term, count == 2);
                return env -> number(arguments.get(0).eval(env)) > number(arguments.get(1).eval(env));
            }
            case "length" -> {
                require(term, count == 1);
                return env -> (long) text(arguments.get(0).eval(env)).length();
            }
            case "cidr" -> {
                require(term, count == 1);
                return env -> {
                    var cidr = TrustCidr.parse(text(arguments.get(0).eval(env)));
                    return cidr.isPresent() && !env.user().ipAddress().isEmpty()
                            && cidr.get().contains(env.user().ipAddress());
                };
            }
            case "ipvsix" -> {
                require(term, count == 0);
                return env -> env.user().ipAddress().contains(":");
            }
            case "channel" -> {
                require(term, count == 1);
                return env -> env.state().channels().stream()
                        .anyMatch(channel -> channel.memberNumerics().contains(env.user().numeric())
                                && channel.name().equalsIgnoreCase(text(arguments.get(0).eval(env))));
            }
            default -> {
                Node field = field(term.name(), arguments);
                if (field == null) {
                    throw new ParseException("Unknown function: " + term.name());
                }
                return field;
            }
        }
    }

    private static Node regex(Term term, List<Node> arguments) throws ParseException {
        if (term.arguments().get(1) instanceof String pattern) {
            Pattern compiled;
            try {
                compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
            } catch (RuntimeException ex) {
                throw new ParseException("Invalid regular expression");
            }
            return env -> compiled.matcher(text(arguments.get(0).eval(env))).find();
        }
        throw new ParseException("regex: the pattern must be a literal");
    }

    /** User attributes; with one argument they act as a glob match (for example {@code (host *.example.com)}). */
    private static Node field(String name, List<Node> arguments) throws ParseException {
        Node value = switch (name) {
            case "nick" -> env -> env.user().nick();
            case "ident" -> env -> env.user().ident();
            case "host" -> env -> env.user().host();
            case "realname" -> env -> env.user().realName();
            case "away" -> env -> env.user().awayMessage();
            case "authname" -> env -> env.user().accountName();
            case "authid" -> env -> env.user().accountId();
            case "authts" -> env -> env.user().accountTimestamp();
            case "timestamp" -> env -> env.user().signonTimestamp();
            case "age" -> env -> Math.max(0, env.now() - env.user().signonTimestamp());
            case "ip" -> env -> env.user().ipAddress();
            case "modes" -> env -> modeText(env.user());
            case "channels" -> env -> env.state().channels().stream()
                    .filter(channel -> channel.memberNumerics().contains(env.user().numeric())).count();
            case "server" -> env -> env.state().serverByNumeric(env.user().serverNumeric())
                    .map(P10Server::name).orElse(env.user().serverNumeric());
            case "hostmask" -> env -> {
                P10User user = env.user();
                String mask = user.nick() + "!" + user.ident() + "@" + user.host();
                return arguments.stream().anyMatch(node -> "realname".equals(node.eval(env)))
                        ? mask + "\r" + user.realName() : mask;
            };
            default -> null;
        };
        if (value == null) {
            return null;
        }
        if (name.equals("hostmask") || arguments.isEmpty()) {
            return value;
        }
        if (arguments.size() > 1) {
            throw new ParseException(name + ": usage: (" + name + ") or (" + name + " pattern)");
        }
        return env -> GlineStore.glob(text(arguments.get(0).eval(env))).matcher(text(value.eval(env))).matches();
    }

    private static void require(Term term, boolean valid) throws ParseException {
        if (!valid) {
            throw new ParseException(term.name() + ": wrong number of arguments");
        }
    }

    // ------------------------------------------------------------------- values

    private static String modeText(P10User user) {
        StringBuilder modes = new StringBuilder("+");
        user.modes().stream().sorted().forEach(modes::append);
        return modes.toString();
    }

    private static boolean truth(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.longValue() != 0;
        }
        return value instanceof String string && !string.isEmpty() && !string.equals("0");
    }

    private static String text(Object value) {
        return value instanceof Boolean flag ? (flag ? "1" : "0") : String.valueOf(value);
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static boolean same(Object first, Object second) {
        if (first instanceof Number || second instanceof Number) {
            return number(first) == number(second);
        }
        return text(first).equalsIgnoreCase(text(second));
    }
}
