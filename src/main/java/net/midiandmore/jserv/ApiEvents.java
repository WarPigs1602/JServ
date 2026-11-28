package net.midiandmore.jserv;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import java.time.Instant;

/** Converts network events into the JSON pushed to WebSocket clients. */
final class ApiEvents {
    static JsonObject toJson(P10Event event) {
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("type", event.getClass().getSimpleName())
                .add("time", Instant.now().toString());
        if (event instanceof P10Event.ServerIntroduced e) {
            b.add("server", e.server().name());
        }
        if (event instanceof P10Event.ServerLinked e) {
            b.add("server", e.server().name());
        }
        if (event instanceof P10Event.ServerRemoved e) {
            b.add("server", e.server().name());
        }
        if (event instanceof P10Event.UserIntroduced e) {
            b.add("nick", e.user().nick());
        }
        if (event instanceof P10Event.NickChanged e) {
            b.add("oldNick", e.previous().nick()).add("nick", e.current().nick());
        }
        if (event instanceof P10Event.UserRemoved e) {
            b.add("nick", e.user().nick()).add("reason", nz(e.reason()));
        }
        if (event instanceof P10Event.ChannelCreated e) {
            b.add("channel", e.channel().name()).add("nick", e.creator().nick());
        }
        if (event instanceof P10Event.ChannelBurst e) {
            b.add("channel", e.channel().name());
        }
        if (event instanceof P10Event.ChannelTopicChanged e) {
            b.add("channel", e.channel().name())
                    .add("topic", nz(e.channel().topic()));
        }
        if (event instanceof P10Event.ChannelModesChanged e) {
                var args = Json.createArrayBuilder();
                e.arguments().forEach(args::add);
                b.add("channel", e.channel().name()).add("modes", nz(e.modeChange())).add("arguments", args);
            
        }
        if (event instanceof P10Event.MessageReceived e) {
                // Only public channel traffic is exposed; private messages to services may contain secrets.
                if (!e.target().startsWith("#")) {
                    return null;
                }
                b.add("nick", nz(e.sourceNick())).add("channel", e.target()).add("message", nz(e.message()))
                        .add("notice", e.notice());
            
        }
        if (event instanceof P10Event.UserJoined e) {
            b.add("nick", e.user().nick()).add("channel", e.channel().name());
        }
        if (event instanceof P10Event.UserParted e) {
            b.add("nick", e.user().nick()).add("channel", e.channel().name())
                    .add("reason", nz(e.reason()));
        }
        if (event instanceof P10Event.UserKicked e) {
            b.add("nick", e.user().nick()).add("channel", e.channel().name())
                    .add("reason", nz(e.reason()));
        }
        if (event instanceof P10Event.UserModesChanged e) {
            b.add("nick", e.current().nick());
        }
        if (event instanceof P10Event.UserAccountChanged e) {
            b.add("nick", e.current().nick())
                    .add("account", nz(e.current().accountName()));
        }
        if (event instanceof P10Event.UserAwayChanged e) {
            b.add("nick", e.current().nick())
                    .add("away", !nz(e.current().awayMessage()).isEmpty());
        }
        if (event instanceof P10Event.UserHostChanged e) {
            b.add("nick", e.current().nick());
        }
        if (event instanceof P10Event.UserCloaksChanged e) {
            b.add("nick", e.current().nick());
        }
        if (event instanceof P10Event.UnhandledCommand
                || event instanceof P10Event.ServerJupeReceived) {
            return null;
        }
        return b.build();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }
}
