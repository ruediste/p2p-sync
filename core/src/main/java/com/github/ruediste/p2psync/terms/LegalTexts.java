package com.github.ruediste.p2psync.terms;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * The texts of the web page which are also shown in the apps, so there is only one
 * source. The build includes the files of the directory {@code web}.
 */
public enum LegalTexts {
    TERMS("terms"),
    PRIVACY_POLICY("privacy");

    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---\n.*?\n---\n", Pattern.DOTALL);
    private static final Pattern HEADING = Pattern.compile("^#+ ", Pattern.MULTILINE);
    private static final Pattern LIST = Pattern.compile("^- ", Pattern.MULTILINE);
    /** Within the page. */
    private static final Pattern INTERNAL_LINK = Pattern.compile("\\[([^]]+)]\\(#[^)]+\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^]]+)]\\(([^)]+)\\)");

    private final String name;

    LegalTexts(String name) {
        this.name = name;
    }

    public String webPage() {
        return "https://ruediste.github.io/p2p-sync/" + name;
    }

    /** As plain text. */
    public String text() {
        try (var in = LegalTexts.class.getResourceAsStream("/legal/" + name + ".md")) {
            if (in == null)
                throw new IllegalStateException("The build does not contain " + name + ".md");
            return toPlainText(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Only supports headings, lists and links. */
    static String toPlainText(String markdown) {
        String text = FRONT_MATTER.matcher(markdown).replaceFirst("");
        text = HEADING.matcher(text).replaceAll("");
        text = LIST.matcher(text).replaceAll("\u2022 ");
        text = INTERNAL_LINK.matcher(text).replaceAll("$1");
        return LINK.matcher(text).replaceAll("$1 ($2)").strip();
    }
}
