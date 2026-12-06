package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class AfterRuns {
    private AfterRuns() {
    }

    static void run(Path cwd, Project p, Graph g, String step, String profile) {
        List<String> names = new ArrayList<>(List.of(step));
        if (profile != null) names.add(step + ":" + profile);
        boolean declared = !p.root.declaredExtensions.isEmpty();
        if (!declared && InstalledExtension.globalDirs().isEmpty()) return;
        for (InstalledExtension e : InstalledExtension.all(p, declared ? g : null, true)) {
            for (String name : names) {
                List<String> run = e.descriptor().after().get(name);
                if (run == null) continue;
                Log.step("After", name + " -> " + e.id());
                int code = ExtensionCommand.launch(cwd, p, e, run, Map.of());
                if (code != 0)
                    throw new JpmException(e.id() + " failed after " + name + " with exit code " + code, code);
            }
        }
    }
}
