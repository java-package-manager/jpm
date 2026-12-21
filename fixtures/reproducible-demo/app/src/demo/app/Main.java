package demo.app;

import demo.lib.Greeter;

import java.util.ServiceLoader;

public class Main {
    public static void main(String[] args) {
        for (Greeter g : ServiceLoader.load(Greeter.class, Thread.currentThread().getContextClassLoader())) {
            System.out.println(g.greet("bundle"));
        }
    }
}
