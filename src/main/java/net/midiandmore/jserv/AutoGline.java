package net.midiandmore.jserv;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;

/** Sets G-Lines for services that detect abusive clients on their own (ProxyScan and TrojanScan). */
final class AutoGline {
    private static final Logger LOG = Logger.getLogger(AutoGline.class.getName());
    private static final int MAX_REASON_LENGTH = 255;

    private AutoGline() {
    }

    /**
     * Stores the G-Line and sends it to the network; returns false if it was refused (unusable mask or
     * failing the same sanity checks as OperServ) or an equally long G-Line already exists.
     */
    static boolean set(ServiceContext context, GlineStore store, String creator, String mask, long duration,
            String reason) {
        if (GlineStore.normalize(mask) == null || duration <= 0) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        String text = reason.replaceAll("\\p{Cntrl}", " ");
        if (text.length() > MAX_REASON_LENGTH) {
            text = text.substring(0, MAX_REASON_LENGTH);
        }
        GlineStore.Gline gline = new GlineStore.Gline(mask, creator, text, now + duration, now, true);
        String problem = GlineStore.sanityProblem(gline, now);
        if (problem != null) {
            LOG.warning("Not setting the automatic G-Line " + mask + ": " + problem);
            return false;
        }
        if (store != null) {
            GlineStore.Gline existing = store.find(mask);
            if (existing != null && existing.activeAt(now) && existing.expire() >= now + duration) {
                return false;
            }
            store.put(gline);
            store.commit(creator + " G-Line on '" + mask + "'", List.of(gline),
                    Collections.singletonList(existing), 0, 0, now);
        }
        context.sendRaw(context.serverNumeric() + " GL * +" + mask + " " + duration + " " + now + " :" + text);
        return true;
    }
}
