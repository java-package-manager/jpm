package dev.jpm.api.model;

import java.util.List;

/**
 * What {@code check/run} found: every problem of every check that ran.
 *
 * @param problems the problems, each naming the check that found it ({@link Problem#check()})
 * @param ran      the ids of the checks that ran; a check skipped because an earlier one failed is not among them
 * @since 0.12.0
 */
public record CheckReport(List<Problem> problems, List<String> ran) {
    /**
     * Whether any problem is an error, which fails {@code jpm check}.
     *
     * @return true when one is
     * @since 0.12.0
     */
    public boolean failed() {
        return problems.stream().anyMatch(p -> "error".equals(p.severity()));
    }
}
