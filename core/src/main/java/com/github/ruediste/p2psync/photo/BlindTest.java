package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

/**
 * Lets the user guess which version of a photo is the original, without telling which
 * quality is compared. Not thread safe.
 */
public final class BlindTest {
    public enum Answer {
        /** The left version, or the one shown first. */
        FIRST,
        /** The right version, or the one shown by swapping. */
        SECOND, CANNOT_TELL
    }

    /** A photo which was reduced with a quality. */
    public record Pair(int photo, PhotoQuality quality) {
    }

    /** @param originalFirst whether the original is the left version, or the one shown first */
    public record Question(Pair pair, boolean originalFirst) {
    }

    /** How often the user has recognized the original. */
    public record Summary(PhotoQuality quality, int zoom, int right, int wrong, int cannotTell) {
    }

    private record Key(PhotoQuality quality, int zoom) implements Comparable<Key> {
        private static final Comparator<Key> ORDER = Comparator
                .<Key>comparingInt(key -> -key.quality.targetScore()).thenComparingInt(Key::zoom);

        @Override
        public int compareTo(Key other) {
            return ORDER.compare(this, other);
        }
    }

    private final List<Question> questions;
    private final TreeMap<Key, Summary> summaries = new TreeMap<>();
    private int answered;

    public BlindTest(List<Pair> pairs, Random random) {
        var mixed = new ArrayList<>(pairs);
        for (int i = mixed.size() - 1; i > 0; i--)
            Collections.swap(mixed, i, random.nextInt(i + 1));
        questions = mixed.stream().map(pair -> new Question(pair, random.nextBoolean())).toList();
    }

    /** {@code null} if all questions are answered. */
    public Question question() {
        return answered < questions.size() ? questions.get(answered) : null;
    }

    public int answered() {
        return answered;
    }

    public int count() {
        return questions.size();
    }

    /**
     * Answers the current question, and continues with the next one.
     *
     * @param zoom used when answering
     */
    public void answer(Answer answer, int zoom) {
        var question = question();
        if (question == null)
            throw new IllegalStateException("All questions are answered");
        boolean unknown = answer == Answer.CANNOT_TELL;
        boolean right = !unknown && question.originalFirst == (answer == Answer.FIRST);
        var quality = question.pair.quality;
        summaries.merge(new Key(quality, zoom), new Summary(quality, zoom, right ? 1 : 0, unknown || right ? 0 : 1,
                unknown ? 1 : 0), (a, b) -> new Summary(quality, zoom, a.right + b.right, a.wrong + b.wrong,
                        a.cannotTell + b.cannotTell));
        answered++;
    }

    /** For each target and enlargement with an answer, starting with the highest quality. */
    public List<Summary> summary() {
        return List.copyOf(summaries.values());
    }
}
