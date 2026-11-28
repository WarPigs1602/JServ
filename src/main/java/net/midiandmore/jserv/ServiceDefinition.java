package net.midiandmore.jserv;

import java.util.Map;

public record ServiceDefinition(
        String type, String nick, String ident, String account, String description, Map<String, String> options) {
    public ServiceDefinition(String type, String nick, String ident, String account, String description) {
        this(type, nick, ident, account, description, Map.of());
    }

    public ServiceDefinition {
        requireToken(type, "type");
        requireToken(nick, "nick");
        requireToken(ident, "ident");
        requireToken(account, "account");
        if (description == null || description.isBlank()
                || description.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("description must not be blank or contain line breaks");
        }
        options = Map.copyOf(options);
    }

    /** Every service joins the service channel unless joinServiceChannel is set to false. */
    public boolean joinsServiceChannel() {
        String configured = options.get("joinServiceChannel");
        if (configured != null) {
            return Boolean.parseBoolean(configured);
        }
        return true;
    }

    private static void requireToken(String value, String name) {
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isWhitespace)
                || value.chars().anyMatch(character -> Character.isISOControl(character) || character == ':')) {
            throw new IllegalArgumentException(name + " must be a non-empty token without whitespace");
        }
    }
}
