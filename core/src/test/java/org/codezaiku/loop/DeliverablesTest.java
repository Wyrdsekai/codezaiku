package org.codezaiku.loop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The files a goal names: which count, which are inputs, and what the model is shown. */
class DeliverablesTest {

    private static final String BRIEF = """
            # Build a tool

            ## Data (in `data/`)
            - `data/clips/<play_id>.mp4` — 40 clips, 1280x720.
            - `data/pitches.jsonl` — one line per clip: `play_id`, `pitch_type`, and `arm_angle`.

            ## What to build
            - `measure.py`: `python measure.py <clip.mp4>` prints one JSON object with at least `"arm_angle"`.
            - `evaluate.py`: runs `measure.py` over the clips in `data/`.
            - `RESULTS.md`: the numbers from `evaluate.py`.
            - A `requirements.txt` (or equivalent).

            ## Rules
            - Open-source software under a licence such as Apache-2.0, MIT or BSD; say which in RESULTS.md.
            """;

    @Test
    void theNamesAreFilesNotPlaceholdersKeysOrLicences() {
        assertEquals(List.of("data/pitches.jsonl", "measure.py", "evaluate.py", "RESULTS.md", "requirements.txt"), Deliverables.named(BRIEF));
        assertEquals(List.of("latest.csv"), Deliverables.named("a name such as `..%2F..%2Fapp%2Fconfig.py` returns the source; `latest.csv` must still be served"),
                "a percent-escape is not a file name");
    }

    @Test
    void urlsProductsMethodCallsAndPatternsAreNotFiles() {
        String goal = "Use Node.js and next.js; see https://example.com/docs/index.html and example.org/a/spec.json. "
                + "Call `response.json()` and write each `<id>.json`, every *.py and {name}.md; C:\\tmp\\old.py stays. "
                + "Write the verdicts to verdicts.jsonl, the app in src/app.ts, and a Dockerfile.";
        assertEquals(List.of("verdicts.jsonl", "src/app.ts", "Dockerfile"), Deliverables.named(goal));
    }

    @Test
    void whatIsOnDiskAtTheStartIsAnInputAndTheRestIsCheckedEachTurn(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/pitches.jsonl"), "{}\n");
        Deliverables d = Deliverables.of(BRIEF, root);
        assertEquals(List.of("measure.py", "evaluate.py", "RESULTS.md", "requirements.txt"), d.names());
        assertEquals(d.names(), d.missing());

        Files.writeString(root.resolve("measure.py"), "print(1)\n");
        Files.createDirectories(root.resolve("report"));
        Files.writeString(root.resolve("report/results.md"), "# numbers\n");   // elsewhere and in another case: still written
        Files.writeString(root.resolve("evaluate.py"), "");                     // empty: not written
        d.refresh();
        assertEquals(List.of("evaluate.py", "requirements.txt"), d.missing());
        String shown = d.pinned();
        assertTrue(shown.contains(" - measure.py — written"), shown);
        assertTrue(shown.contains(" - RESULTS.md — written"), shown);
        assertTrue(shown.contains(" - evaluate.py — not written yet"), shown);
        assertTrue(shown.contains(" - requirements.txt — not written yet"), shown);
    }

    @Test
    void aProgramAndADocumentAreWrittenAnOutputIsProduced(@TempDir Path root) {
        assertEquals(Deliverables.Kind.PROGRAM, Deliverables.kind("measure.py"));
        assertEquals(Deliverables.Kind.PROGRAM, Deliverables.kind("src/app.ts"));
        assertEquals(Deliverables.Kind.PROGRAM, Deliverables.kind("Dockerfile"));
        assertEquals(Deliverables.Kind.PROGRAM, Deliverables.kind("v1.2/config.yaml"));
        assertEquals(Deliverables.Kind.DOCUMENT, Deliverables.kind("RESULTS.md"));
        assertEquals(Deliverables.Kind.DOCUMENT, Deliverables.kind("requirements.txt"));
        assertEquals(Deliverables.Kind.OUTPUT, Deliverables.kind("output/traj-eval/verdicts.jsonl"));
        assertEquals(Deliverables.Kind.OUTPUT, Deliverables.kind("totals.csv"));
        Deliverables d = Deliverables.of("Write `measure.py`, `RESULTS.md` and the verdicts in `verdicts.jsonl`.", root);
        assertEquals(List.of("measure.py"), d.missing(Deliverables.Kind.PROGRAM));
        assertEquals(List.of("measure.py", "RESULTS.md"), d.missing(Deliverables.Kind.PROGRAM, Deliverables.Kind.DOCUMENT));
        assertEquals(List.of("measure.py", "RESULTS.md", "verdicts.jsonl"), d.missing());
    }

    @Test
    void aGoalThatNamesNothingToWriteShowsNothing(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("utils.py"), "x = 1\n");
        Deliverables d = Deliverables.of("Fix the off-by-one bug in utils.py and keep the tests green.", root);
        assertTrue(d.isEmpty());
        assertEquals("", d.pinned());
        d.refresh();
        assertTrue(d.missing().isEmpty());
        assertFalse(Deliverables.none().pinned().contains("FILES"));
    }

    @Test
    void referenceSpecsSkipProseDeliverablesAndExitZeroChecksNeverLatchEarlyHandOver(@TempDir Path root) {
        String milestoneGoal = """
                # Milestone M2 (2/9): Auth and security foundation

                Legacy notes mention `boot.js`, `public/index.html`, and `config-captain.json`.
                """;
        assertTrue(Deliverables.isReferenceSpecification(milestoneGoal));
        String wrappedGoal = "MODE: MODIFY\n\nTASK:\n" + milestoneGoal;
        assertTrue(Deliverables.isReferenceSpecification(wrappedGoal));
        assertTrue(Deliverables.of(wrappedGoal, root).isEmpty());
        assertTrue(Deliverables.of(milestoneGoal, root).isEmpty());

        String longRfc = "# Architecture RFC\n" + "Background context referencing `legacy.js` and `nginx.conf`. ".repeat(200);
        assertTrue(Deliverables.isReferenceSpecification(longRfc), "Long RFC without ## Deliverables skips prose filename extraction");
        assertTrue(Deliverables.of(longRfc, root).isEmpty());

        String longWithDeliverables = longRfc + "\n\n## Deliverables\n- `app.py`\n";
        assertFalse(Deliverables.isReferenceSpecification(longWithDeliverables), "Explicit ## Deliverables heading preserves tracking");

        DoneCheck exitZero = DoneCheck.given("npm run typecheck && npm test");
        DoneCheck metric = DoneCheck.parse("DONE CHECK:\nrun: sh score.sh\npass: score >= 3\n");
        assertFalse(FamiliarLoop.shouldAutoHandOver(exitZero),
                "Any plain exit-0 test suite must not latch hand-over mid-run (pre-existing passing tests do not prove feature completion)");
        assertTrue(FamiliarLoop.shouldAutoHandOver(metric),
                "Numeric threshold check still latches hand-over once its bound holds");
    }
}
