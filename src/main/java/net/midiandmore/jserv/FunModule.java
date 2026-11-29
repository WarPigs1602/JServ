package net.midiandmore.jserv;

import java.util.List;
import java.util.Locale;

/** HORSE, CARROT and FACEPALM; ported from the newserv horse, carrot and facepalm modules. */
final class FunModule implements OperServModule {
    private static final List<String> HORSE = List.of(
            "       _ ___,;;;^",
            "    ,;( )__, )~\\|",
            "   ;; //   '--;",
            "   '  ;\\    |");
    private static final List<String> FACEPALM = List.of(
            "  .-'---`-.",
            ",'          `.",
            "|             \\",
            "|              \\",
            "\\           _  \\",
            ",\\  _    ,'-,/-)\\",
            "( * \\ \\,' ,' ,'-)",
            " `._,)     -',-')",
            "   \\/         ''/",
            "    )        / /",
            "   /       ,'-'");

    private static final List<Spec> COMMANDS = List.of(
            new Spec("horse", OperServService.NO_OPERED, 2, "Usage: horse <target>\nSpams a horse at target."),
            new Spec("carrot", OperServService.NO_OPERED, 2, "Usage: carrot <#channel|user> ?user?\nGives a carrot to a user or channel."),
            new Spec("facepalm", OperServService.NO_OPERED, 2, "Usage: facepalm <target>\nSpams a facepalm at target."));

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        if (args.length < 1) {
            return host.usage(context, actor, command);
        }
        P10User victim = context.networkState().userByNick(args[0]).orElse(null);
        P10Channel channel = victim == null ? context.networkState().channel(args[0]).orElse(null) : null;
        if (victim == null && channel == null) {
            host.tell(context, actor, "Can't find " + args[0] + ".");
            return false;
        }
        String name = command.name().toLowerCase(Locale.ROOT);
        List<String> lines = switch (name) {
            case "horse" -> HORSE;
            case "facepalm" -> FACEPALM;
            default -> List.of(carrotLine(victim, channel, args));
        };
        for (String line : lines) {
            if (victim != null) {
                host.tell(context, victim, line);
            } else {
                context.sendRaw(context.serviceNumeric() + " P " + channel.name() + " :" + line);
            }
        }
        String subject = victim != null ? victim.nick() : channel.name();
        host.tell(context, actor, switch (name) {
            case "horse" -> victim != null ? "Gave " + subject + " a horse." : "Spammed horse in " + subject + ".";
            case "facepalm" -> victim != null ? "Gave " + subject + " a facepalm."
                    : "Spammed facepalm in " + subject + ".";
            default -> victim != null ? "Gave " + subject + " a carrot." : "Used carrot in " + subject + ".";
        });
        return true;
    }

    private static String carrotLine(P10User victim, P10Channel channel, String[] args) {
        if (victim != null) {
            return "\u0001ACTION ger " + victim.nick() + " en morot\u0001";
        }
        return args.length > 1 ? "\u0001ACTION ger " + clean(args[1]) + " en morot\u0001"
                : "\u0001ACTION waves a carrot around menacingly.\u0001";
    }

    private static String clean(String value) {
        return value.replaceAll("\\p{Cntrl}", "");
    }
}
