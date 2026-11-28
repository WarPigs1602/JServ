package net.midiandmore.jserv;

public final class ChanServServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "chanserv";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        ChanServStore store = new ChanServStore(database);
        String authUrl = definition.options().get("authUrl");
        if (authUrl != null && !authUrl.isBlank()) {
            store.configureAuthId(authUrl, definition.options().get("authSecret"),
                    Long.parseLong(definition.options().getOrDefault("authTtlMinutes", "60")) * 60L);
        }
        return new ChanServService(store,
                Boolean.parseBoolean(definition.options().getOrDefault("extendedModes", "false")));
    }
}
