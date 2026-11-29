package net.midiandmore.jserv;

public final class TrojanScanServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "trojanscan";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new TrojanScanService(definition, database);
    }
}
