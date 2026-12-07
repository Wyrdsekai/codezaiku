package org.codezaiku.run;

import org.codezaiku.FamiliarMain;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The options of a job ({@code run}, {@code review}) are one table both parsers read ({@link RunVerb.Args#takes}): every option in it is
 * in the usage text the program prints, and an option of run alone is refused by review in a sentence.
 */
class UsageListsEveryOptionTest {

    /** The usage text, as the program prints it when it is given no verb it knows. */
    static String usage() {
        String text = FamiliarMain.usageText();
        assertTrue(text.contains("INTEGRATION — three ways another program drives CodeZaiku"), "the usage text");
        return text;
    }

    @Test void everyOptionOfAJobIsInTheUsageText() {
        String usage = usage();
        List<String> missing = new ArrayList<>();
        for (String verb : List.of("run", "review", "ask"))
            for (String o : RunVerb.Args.takes(verb))
                if (!Pattern.compile("(?<![\\w-])" + Pattern.quote(o) + "(?![\\w-])").matcher(usage).find()) missing.add(verb + " " + o);
        assertEquals(List.of(), missing, "every option the parsers take is in the usage text");
    }

    /** 2b, 9: an option a review job does not know is refused, never left to shift its value into the scope, the drive or the turns. */
    @Test void reviewRefusesAnOptionItDoesNotKnow() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RunVerb.Args.parseReview(new String[]{"proj", "--foo", "bar", "--output-format", "json"}));
        assertEquals("--foo is not an option of review", e.getMessage());
    }

    @Test void reviewRefusesAnOptionOfRunAlone() {
        for (String o : RunVerb.Args.RUN_OWN.keySet()) {
            if (RunVerb.Args.REVIEW_OWN.containsKey(o)) continue;
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parseReview(new String[]{"proj", o, "x"}), o);
            assertEquals(o + " is an option of run, not of review", e.getMessage());
        }
    }
}
