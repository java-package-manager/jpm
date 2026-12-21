package demo.plugin;

import demo.lib.Greeter;

public class Plugin {
    public String enable() {
        return Greeter.ending(Greeter.Ending.LOUD).greet("plugin");
    }
}
