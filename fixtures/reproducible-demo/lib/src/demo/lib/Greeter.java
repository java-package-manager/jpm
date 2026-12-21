package demo.lib;

import java.util.function.Function;

/**
 * Greets someone.
 */
public interface Greeter {
    /**
     * The greeting for {@code who}.
     */
    String greet(String who);

    /**
     * How a greeting ends.
     */
    enum Ending {
        /** With a full stop. */
        CALM,
        /** With an exclamation mark. */
        LOUD
    }

    /**
     * A greeter that ends its greetings in one way.
     */
    static Greeter ending(Ending ending) {
        Function<String, String> end = s -> switch (ending) {
            case CALM -> s + ".";
            case LOUD -> s + "!";
        };
        return who -> end.apply(org.apache.commons.text.WordUtils.capitalize(who));
    }
}
