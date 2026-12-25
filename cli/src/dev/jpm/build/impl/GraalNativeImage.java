package dev.jpm.build.impl;

import dev.jpm.build.Builder;
import dev.jpm.build.NativeExtensions;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class GraalNativeImage implements NativeExtensions.NativeImage {
    @Override
    public Jdk graalvm(JavaSpec java, boolean install) {
        return Builder.graalvm(java, install);
    }

    @Override
    public int run(Jdk graalvm, List<String> options, List<Path> classpath, String mainClass, Path out) {
        return Exec.inherit(
                out.getParent(),
                Builder.nativeImageCommand(graalvm, options, classpath, out, mainClass),
                Map.of()
        );
    }
}
