package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FsTest {
    @Test
    void deleteTreeRemovesReadOnlyFiles(@TempDir Path tmp) {
        Path dir = tmp.resolve("repo/.git/objects/4b");
        Path object = dir.resolve("9901068d0288ce5899d1859d70655dd48feacc");
        Fs.write(object, "blob");
        assertTrue(object.toFile().setReadOnly());
        Fs.deleteTree(tmp.resolve("repo"));
        assertFalse(Files.exists(tmp.resolve("repo")));
    }

    @Test
    void theSameFileCanBeWrittenManyTimesAtOnce(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("f.txt");
        int threads = 4;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CyclicBarrier start = new CyclicBarrier(threads);
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                writes.add(pool.submit(() -> {
                    start.await();
                    for (int n = 0; n < 50; n++) Fs.write(file, "text");
                    return null;
                }));
            }
            for (Future<?> w : writes) w.get();
        }
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(List.of(file), files.toList());
        }
        assertEquals("text", Fs.read(file));
    }
}
