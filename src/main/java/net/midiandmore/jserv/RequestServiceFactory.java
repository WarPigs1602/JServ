package net.midiandmore.jserv;

public final class RequestServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "request";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new RequestService(new ChanServStore(database), database, definition.options());
    }
}
