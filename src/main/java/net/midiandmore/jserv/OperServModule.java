package net.midiandmore.jserv;

import java.util.List;

/** A group of OperServ commands that lives in its own class (the counterpart of a newserv control module). */
interface OperServModule {
    /** Command registration: {@code help} starts with a "Usage:" line followed by the description. */
    record Spec(String name, int level, int maxParams, String help) {
    }

    /** What OperServ offers to its modules. */
    interface Host {
        void tell(ServiceContext context, P10User user, String text);

        void wall(ServiceContext context, int level, int noticeLevel, String text);

        /** Prints the first help line of the command and returns false. */
        boolean usage(ServiceContext context, P10User user, Spec command);

        GlineStore glines();

        /** Stores a G-Line and sends it to the other servers. */
        void applyGline(ServiceContext context, GlineStore.Gline gline);

        boolean isService(ServiceContext context, P10User user);

        /** nick!ident@host, followed by /account for authenticated users. */
        String describe(P10User user);

        /** Time stamp formatter shared by the OperServ listings. */
        String formatTime(long seconds);
    }

    List<Spec> commands();

    /** Runs a command; returning false from a usage error lets the module print the usage itself. */
    boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args);

    default void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
    }

    default void onTimer(Host host, ServiceContext context) {
    }

    /** Extra lines for the WHOIS output of a nickname. */
    default List<String> whoisLines(P10User target) {
        return List.of();
    }

    default void close() {
    }
}
