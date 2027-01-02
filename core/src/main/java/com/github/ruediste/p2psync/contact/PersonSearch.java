package com.github.ruediste.p2psync.contact;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Finds people by what has been entered into a search field. All words have to occur in the
 * displayed name, in any order, ignoring upper and lower case and accents.
 */
public final class PersonSearch {
    private final List<String> words;

    public PersonSearch(String text) {
        words = Arrays.stream(simplify(text).split("\\s+")).filter(word -> !word.isEmpty()).toList();
    }

    /** Whether nothing is searched for, so everybody matches. */
    public boolean isEmpty() {
        return words.isEmpty();
    }

    /** @param name as it is displayed */
    public boolean matches(String name) {
        String simplified = simplify(name);
        return words.stream().allMatch(simplified::contains);
    }

    /** The matching people, in the same order. */
    public <T> List<T> filter(List<T> people, Function<? super T, String> name) {
        return isEmpty() ? people : people.stream().filter(person -> matches(name.apply(person))).toList();
    }

    private static String simplify(String text) {
        // upper case, as it has a single form of each letter: "ß" is "SS", and "ς" is "Σ"
        String upper = Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("\\p{Mn}+", "")
                .toUpperCase(Locale.ROOT);
        // Unicode does not regard these as letters with an accent
        return upper.replace('Ø', 'O').replace('Ł', 'L').replace('Đ', 'D').replace("Æ", "AE").replace("Œ", "OE");
    }
}
