package net.midiandmore.jserv;

public final class TrustServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "trusts";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new TrustService(database, definition.options());
    }
}
