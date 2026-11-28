package net.midiandmore.jserv;

import jakarta.json.JsonObject;
import java.util.List;
import java.util.Map;

/** A function a service exposes through the management API. */
public record ApiFunction(String name, String description, List<Param> params, Invoker invoker) {
    /** Declares an accepted parameter; list parameters take a JSON array of strings. */
    public record Param(String name, String description, boolean required, boolean list) {
        public static Param required(String name, String description) {
            return new Param(name, description, true, false);
        }

        public static Param optional(String name, String description) {
            return new Param(name, description, false, false);
        }

        public static Param requiredList(String name, String description) {
            return new Param(name, description, true, true);
        }
    }

    @FunctionalInterface
    public interface Invoker {
        /** Runs the function; throws IllegalArgumentException for rejected input. */
        JsonObject invoke(ServiceContext context, Map<String, List<String>> arguments);
    }

    public ApiFunction {
        if (name == null || !name.matches("[a-z][a-z0-9_]{0,31}") || description == null
                || params == null || invoker == null) {
            throw new IllegalArgumentException("Invalid API function definition");
        }
        params = List.copyOf(params);
    }
}
