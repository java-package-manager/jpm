package demo.impl;

public class Fancy implements demo.lib.Greeter {
    public String greet(String who) {
        return org.apache.commons.text.WordUtils.capitalizeFully("hello " + who);
    }
}
