package org.capnproto;

import java.io.IOException;
import java.nio.channels.Channels;

/**
 * Command-line entry point for the Java Cap'n Proto schema compiler plugin.
 *
 * <p>The plugin follows the standard {@code capnp compile} plugin protocol: it reads a
 * {@link Schema.CodeGeneratorRequest} from stdin and writes generated Java files relative to the
 * current working directory.</p>
 */
public final class CapnpcJavaMain {
    private CapnpcJavaMain() {
    }

    public static void main(final String[] args) throws IOException {
        try {
            final MessageReader reader = Serialize.read(Channels.newChannel(System.in));
            final Schema.CodeGeneratorRequest.Reader request =
                    reader.getRoot(Schema.CodeGeneratorRequest.factory);
            new Generator(request).run();
        } catch (final Generator.GeneratorException e) {
            System.err.println("capnpc-java: " + e.getMessage());
            System.exit(1);
        }
    }
}
