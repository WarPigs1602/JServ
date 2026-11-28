package net.midiandmore.jserv;

public interface P10ServiceFactory {
    String type();

    P10Service create(ServiceDefinition definition);

    /** Creates the service with the central database; services without storage ignore it. */
    default P10Service create(ServiceDefinition definition, Database database) {
        return create(definition);
    }
}
