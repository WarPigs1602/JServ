package net.midiandmore.jserv;

import java.util.Map;

public final class NickHistoryServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "nickhistory";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        int retentionDays = Integer.parseInt(definition.options().getOrDefault("retentionDays", "90"));
        return new NickHistoryService(database, retentionDays);
    }
}
