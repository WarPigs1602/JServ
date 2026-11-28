package net.midiandmore.jserv;

public final class SpamScanServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "spamscan";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new SpamScanService(definition, database);
    }
}
