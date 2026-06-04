package at.sciens.petzval.render;

/**
 * Fine-grained progress callback handed to a {@link Module}'s {@code apply}
 * (Phase 11.N). A module that does long internal work — DeepInv and Upscayl,
 * which loop over image tiles — calls {@link #report(double)} with its own
 * completion fraction in {@code [0,1]}; the {@link Renderer} maps that onto the
 * overall pipeline fraction and forwards it to the {@code renderEvents}
 * subscription so the UI can show a live percentage.
 *
 * <p>Modules with no meaningful intra-module progress (the cheap light-tier
 * modules) simply ignore the reporter — the renderer already advances the bar
 * at module boundaries.
 */
@FunctionalInterface
public interface ProgressReporter {

    /** Report this module's internal completion fraction, clamped to [0,1]. */
    void report(double fraction);

    /** A reporter that discards progress — for callers that don't stream it
     *  (analyzers, the smoke test, export/thumbnail renders). */
    ProgressReporter NOOP = fraction -> { };
}
