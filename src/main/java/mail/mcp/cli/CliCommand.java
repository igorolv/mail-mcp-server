package mail.mcp.cli;

import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import org.springframework.beans.factory.ObjectFactory;

import java.io.PrintStream;

/** Only the selected command is registered as a Spring bean. */
public interface CliCommand {
    int run(String[] args, PrintStream out);

    /** Defer reading connections.json until after usage checks. Never print configuration details. */
    static ConnectionDefinition select(ObjectFactory<ConnectionRegistry> registry, String name, PrintStream out) {
        final ConnectionRegistry connections;
        try {
            connections = registry.getObject();
        } catch (RuntimeException e) {
            out.println("RESULT: FAILED (invalid connections configuration; check the file locally)");
            return null;
        }
        for (var definition : connections.definitions()) {
            if (definition.name().equals(name) && definition.usable()) { return definition; }
        }
        out.println("RESULT: FAILED (choose one valid connection by name)");
        return null;
    }
}
