package net.midiandmore.jserv;

public final class A4StatsServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "a4stats";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new A4StatsService(database, definition.options());
    }
}
