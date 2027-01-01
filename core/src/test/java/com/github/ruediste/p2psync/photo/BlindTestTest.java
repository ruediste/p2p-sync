package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.BlindTest.Answer;
import com.github.ruediste.p2psync.photo.BlindTest.Pair;
import com.github.ruediste.p2psync.photo.BlindTest.Summary;

class BlindTestTest {
    private static final PhotoQuality HIGH = PhotoQuality.NO_VISIBLE_DIFFERENCE;
    private static final PhotoQuality LOW = PhotoQuality.UNLESS_ENLARGED;

    /**
     * Each pair is asked once, and the original is on either side. Uses many pairs, so both
     * sides occur with any random numbers.
     */
    @Test
    void allPairsAreAskedInRandomOrder() {
        var pairs = IntStream.range(0, 100).mapToObj(i -> new Pair(i, HIGH)).toList();
        var test = new BlindTest(pairs, new Random(1));
        var asked = new java.util.ArrayList<Pair>();
        int first = 0;
        while (test.question() != null) {
            asked.add(test.question().pair());
            first += test.question().originalFirst() ? 1 : 0;
            test.answer(Answer.CANNOT_TELL, 1);
        }
        assertEquals(new HashSet<>(pairs), new HashSet<>(asked));
        assertEquals(100, asked.size());
        assertEquals(false, asked.equals(pairs));
        assertEquals(true, first > 20 && first < 80, "original first: " + first);
    }

    /**
     * Answers the questions for two targets in a known way, using a different enlargement for one of them. Verifies the
     * numbers for each target and enlargement, and their order.
     */
    @Test
    void summary() {
        var test = new BlindTest(List.of(new Pair(0, LOW), new Pair(0, HIGH), new Pair(1, LOW), new Pair(1, HIGH),
                new Pair(2, LOW)), new Random(2));
        while (test.question() != null) {
            var question = test.question();
            var right = question.originalFirst() ? Answer.FIRST : Answer.SECOND;
            var wrong = question.originalFirst() ? Answer.SECOND : Answer.FIRST;
            if (question.pair().quality().equals(HIGH))
                test.answer(Answer.CANNOT_TELL, 1);
            else
                test.answer(question.pair().photo() == 2 ? wrong : right, question.pair().photo() == 0 ? 4 : 1);
        }
        assertEquals(List.of(new Summary(HIGH, 1, 0, 0, 2), new Summary(LOW, 1, 1, 1, 0), new Summary(LOW, 4, 1, 0, 0)),
                test.summary());
        assertEquals(5, test.answered());
        assertNull(test.question());
        assertThrows(IllegalStateException.class, () -> test.answer(Answer.FIRST, 1));
    }
}
