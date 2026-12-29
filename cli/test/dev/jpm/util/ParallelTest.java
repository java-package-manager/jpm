package dev.jpm.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParallelTest {
    @Test
    void asksAtMostTenAtATimeAndKeepsTheOrder() {
        AtomicInteger open = new AtomicInteger(), most = new AtomicInteger();
        List<Integer> items = IntStream.range(0, 40).boxed().toList();
        var out = Parallel.ask("Checking", "things", items, String::valueOf, i -> {
            try (Connections.Slot ignored = Connections.open()) {
                most.accumulateAndGet(open.incrementAndGet(), Math::max);
                Thread.sleep(20);
                open.decrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return i * 2;
        });
        assertEquals(items, List.copyOf(out.keySet()));
        assertEquals(78, out.get(39));
        assertTrue(most.get() > 1 && most.get() <= Connections.MAX, "open at once: " + most);
    }

    @Test
    void theFirstFailureIsThrownOnceAllAreDone() {
        AtomicInteger done = new AtomicInteger();
        JpmException e = assertThrows(JpmException.class, () -> Parallel.ask(
                "Checking",
                "things",
                List.of(1, 2, 3, 4),
                String::valueOf,
                i -> {
                    done.incrementAndGet();
                    if (i % 2 == 0) throw new JpmException("no " + i);
                    return i;
                }
        ));
        assertEquals("no 2", e.getMessage());
        assertEquals(4, done.get());
    }
}
