package net.midiandmore.jserv;

final class P10Numeric {
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789[]";

    private P10Numeric() {
    }

    static boolean isUserNumeric(String value) {
        return isNumeric(value, 5);
    }

    static boolean isServerNumeric(String value) {
        return isNumeric(value, 2);
    }

    private static boolean isNumeric(String value, int length) {
        return value != null && value.length() == length
                && value.chars().allMatch(character -> ALPHABET.indexOf(character) >= 0);
    }
}
