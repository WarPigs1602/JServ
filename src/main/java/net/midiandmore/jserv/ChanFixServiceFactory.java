package net.midiandmore.jserv;

public final class ChanFixServiceFactory implements P10ServiceFactory {
    @Override
    public String type() {
        return "chanfix";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return create(definition, Database.fromServiceOptions(definition.options()));
    }

    @Override
    public P10Service create(ServiceDefinition definition, Database database) {
        long minimumScoreSeconds = Long.parseLong(
                definition.options().getOrDefault("minimumScoreSeconds", "300"));
        return new ChanFixService(database, minimumScoreSeconds);
    }
}
