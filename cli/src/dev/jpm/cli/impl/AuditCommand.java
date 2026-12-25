package dev.jpm.cli.impl;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.audit.Audit;
import dev.jpm.audit.Report;
import dev.jpm.resolve.Graph;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class AuditCommand extends Command {
    AuditCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "audit";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.DEPENDENCIES,
                "audit",
                "Report locked dependencies with known vulnerabilities (OSV)",
                "Report the locked dependencies with known vulnerabilities, from the OSV database, by package: how the "
                        + "project"
                        + " gets it, each vulnerability's severity, id and the version that fixes it, and the command "
                        + "that fixes"
                        + " them; exits 1 when there are any. `--ignore <id>` (repeatable)"
                        + " accepts one, `--json` prints them as JSON, `--frozen`"
        ));
    }

    @Override
    List<String> flags() {
        return List.of("--ignore", "--json", "--frozen");
    }

    @Override
    List<String> valueOptions() {
        return List.of("--ignore");
    }

    @Override
    Completer.Values completeOption(String option) {
        return Completer.Values.NONE;
    }

    @Override
    int run(List<String> args) {
        boolean json = flag(args, "--json");
        boolean frozen = flag(args, "--frozen");
        Set<String> ignore = new LinkedHashSet<>();
        for (String id; (id = option(args, "--ignore")) != null; ) ignore.add(id);
        noMoreFlags(args);
        if (!args.isEmpty()) throw new JpmException("Usage: jpm audit [--ignore <id>]... [--json] [--frozen]", 2);
        Ctx c = open(frozen);
        Graph g = c.graph();
        List<Audit.Finding> findings;
        try (Log.Progress ignored = Log.working("Auditing", "the locked packages with " + Audit.osvUrl())) {
            findings = Audit.run(c.project(), g, Audit.osvUrl(), ignore);
        }
        if (json) {
            List<Object> out = new ArrayList<>();
            for (Audit.Finding f : findings) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("package", f.pkg());
                m.put("version", f.version());
                m.put("id", f.id());
                m.put("aliases", f.aliases());
                if (f.severity() != null) m.put("severity", f.severity().toLowerCase(Locale.ROOT));
                m.put("summary", f.summary());
                if (f.fixed() != null) m.put("fixed", f.fixed());
                m.put("path", f.path());
                out.add(m);
            }
            Log.out(Jsonc.write(out));
        } else if (findings.isEmpty()) {
            int n = Audit.size(c.project(), g);
            Log.step(
                    "Audited",
                    n + (n == 1 ? " package" : " packages") + ": no known vulnerabilities"
                            + (ignore.isEmpty() ? "" : " (" + ignore.size() + " ignored)")
            );
        } else {
            for (String line : Report.lines(findings, Math.max(60, Math.min(Log.width(), 100)), Log.color()))
                Log.out(line);
            Log.out("");
            Log.info(
                    Log.dim("Details: https://osv.dev/<id>. `jpm audit --ignore <id>` accepts one that does not apply.")
            );
            Log.error(Report.summary(findings));
        }
        return findings.isEmpty() ? 0 : 1;
    }
}
