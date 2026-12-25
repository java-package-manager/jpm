package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.util.JpmException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Calls {
    private Calls() {
    }

    record Given(String option, String raw, String rawValue) {
    }

    record Parsed(List<Given> options, List<String> positional, List<String> passthrough, List<String> normalized) {
    }

    static Map<String, Manifest.ExtensionOption> lookup(Iterable<Manifest.ExtensionOption> options) {
        Map<String, Manifest.ExtensionOption> out = new LinkedHashMap<>();
        for (Manifest.ExtensionOption o : options) {
            out.put(o.name(), o);
            if (o.shortName() != null) out.put(o.shortName(), o);
        }
        return out;
    }

    static Parsed parse(String what, Map<String, Manifest.ExtensionOption> declared, List<String> args) {
        List<Given> options = new ArrayList<>();
        List<String> positional = new ArrayList<>();
        List<String> passthrough = new ArrayList<>();
        List<String> normalized = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--")) {
                passthrough.addAll(args.subList(i, args.size()));
                normalized.addAll(passthrough);
                break;
            }
            if (!a.startsWith("-") || a.equals("-")) {
                positional.add(a);
                normalized.add(a);
                continue;
            }
            int eq = a.indexOf('=');
            String given = eq > 0 ? a.substring(0, eq) : a;
            Manifest.ExtensionOption o = declared.get(given);
            if (o == null) {
                throw new JpmException("Unknown option " + given + " for " + what, 2)
                        .withHint("`" + what + " --help` lists its options");
            }
            String name = o.name();
            String raw = eq > 0 ? name + a.substring(eq) : name;
            if (!o.repeatable() && !seen.add(name)) throw new JpmException(what + " takes " + name + " only once", 2);
            if (o.argument() == null) {
                if (eq > 0) throw new JpmException(name + " of " + what + " takes no value", 2);
                options.add(new Given(name, raw, null));
                normalized.add(raw);
            } else if (eq > 0) {
                options.add(new Given(name, raw, null));
                normalized.add(raw);
            } else {
                if (i + 1 >= args.size() || args.get(i + 1).equals("--"))
                    throw new JpmException(name + " of " + what + " needs a value (<" + o.argument() + ">)", 2);
                String v = args.get(++i);
                options.add(new Given(name, raw, v));
                normalized.add(raw);
                normalized.add(v);
            }
        }
        return new Parsed(options, positional, passthrough, normalized);
    }

    static List<String> validate(String program, Manifest.ExtensionCommand c, List<String> args) {
        String what = program + c.name();
        Parsed p = parse(what, lookup(c.options()), args);
        List<Manifest.ExtensionArgument> params = c.arguments();
        boolean repeats = !params.isEmpty() && params.getLast().repeatable();
        if (p.positional().size() > params.size() && !repeats) {
            String extra = p.positional().get(params.size());
            throw new JpmException(
                    what
                            + (params.isEmpty()
                                    ? " takes no arguments"
                                    : " takes at most " + params.size() + " argument" + (params.size() == 1 ? "" : "s"))
                            + ", but got \"" + extra + "\"",
                    2
            )
                    .withHint("`" + what + " --help` shows how to call it");
        }
        for (int i = p.positional().size(); i < params.size(); i++) {
            if (params.get(i).required()) {
                throw new JpmException(what + " needs <" + params.get(i).name() + ">", 2)
                        .withHint("`" + what + " --help` shows how to call it");
            }
        }
        return p.normalized();
    }

    static Map<ExtensionSet.Action, List<String>> validateAlias(
            String program,
            ExtensionSet.Alias alias,
            List<String> args
    ) {
        String what = program + alias.name();
        Parsed p = parse(what, lookup(union(alias).values()), args);
        if (!p.positional().isEmpty()) {
            throw new JpmException(
                    what + " runs several extensions, so it takes options only, not \"" + p.positional().getFirst()
                            + "\"",
                    2
            )
                    .withHint("give arguments to one of its commands: "
                            + String.join(
                                    ", ",
                                    alias.actions().stream().map(a -> "`" + program + a.command().name() + "`").toList()
                            ));
        }
        if (!p.passthrough().isEmpty()) throw new JpmException(what + " takes options only, not --", 2);
        Map<ExtensionSet.Action, List<String>> out = new LinkedHashMap<>();
        for (ExtensionSet.Action a : alias.actions()) {
            List<String> mine = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Given g : p.options()) {
                Manifest.ExtensionOption o = a.command().option(g.option());
                if (o == null || !o.repeatable() && !seen.add(g.option())) continue;
                mine.add(g.raw());
                if (g.rawValue() != null) mine.add(g.rawValue());
            }
            out.put(a, mine);
        }
        return out;
    }

    static Map<String, Manifest.ExtensionOption> union(ExtensionSet.Alias alias) {
        Map<String, Manifest.ExtensionOption> union = new LinkedHashMap<>();
        for (ExtensionSet.Action a : alias.actions()) {
            for (Manifest.ExtensionOption o : a.command().options()) {
                Manifest.ExtensionOption have = union.get(o.name());
                Manifest.ExtensionOption base = have == null || o.repeatable() && !have.repeatable() ? o : have;
                String shortName = o.shortName() != null ? o.shortName() : have == null ? null : have.shortName();
                union.put(
                        o.name(),
                        new Manifest.ExtensionOption(
                                base.name(),
                                base.argument(),
                                base.repeatable(),
                                base.description(),
                                base.breaks(),
                                shortName
                        )
                );
            }
        }
        return union;
    }
}
