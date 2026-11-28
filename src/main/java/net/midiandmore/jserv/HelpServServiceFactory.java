package net.midiandmore.jserv;

public final class HelpServServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "helpserv";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return new HelpServService(definition.options());
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new HelpServService(database, definition.options());
    }
}
