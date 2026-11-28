package net.midiandmore.jserv;

public final class HostServServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "hostserv";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        return new HostServService(new ChanServStore(database),
                definition.options().getOrDefault("reg_host", ".users.midiandmore.net"));
    }
}
