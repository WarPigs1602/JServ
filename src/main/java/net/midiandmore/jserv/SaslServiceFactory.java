package net.midiandmore.jserv;

public final class SaslServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "sasl";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new SaslService(new ChanServStore(database));
    }
}
