package com.github.ruediste.p2psync.i18n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/** That the web page is complete in German. */
class WebPageTest {
    private static final Path WEB = Path.of("../web");
    /** Headings, entries of lists, rows of tables, links and keys of the texts for scripts. */
    private static final Pattern STRUCTURE = Pattern
            .compile("^(#+ |- |\\||  +[\\w]+:)|]\\(([^)#]*)|\\{\\w+}", Pattern.MULTILINE);

    /**
     * Compares the English pages with the German ones. Verifies that each page exists with
     * the matching address, and has the same headings, lists, tables, links and parameters, so a
     * section added to one of them is not forgotten in the other.
     */
    @Test
    void germanPagesHaveTheSameStructure() throws IOException {
        List<Path> pages;
        try (var files = Files.list(WEB)) {
            pages = files.filter(file -> file.toString().endsWith(".md")).toList();
        }
        assertTrue(pages.size() >= 5);
        for (Path page : pages) {
            String english = Files.readString(page);
            String german = Files.readString(WEB.resolve("de-de").resolve(page.getFileName()));
            assertTrue(german.contains(english.lines().filter(line -> line.startsWith("permalink: ")).findFirst()
                    .orElseThrow().replace(": /", ": /de-de/") + "\n"), page + " has another address");
            if (english.contains("permalink: /privacy\n") || english.contains("permalink: /terms\n")) {
                String binding = "](https://ruediste.github.io/p2p-sync/" + page.getFileName().toString().replace(".md", ")");
                assertTrue(german.contains(binding), page + " does not link to the binding version");
                german = german.replace(binding, "");
            }
            assertEquals(structure(english), structure(german), page.toString());
        }
    }

    /** Verifies that the texts of the layout have the same keys in both languages. */
    @Test
    void layoutIsTranslated() throws IOException {
        var keys = Pattern.compile("^(\\w+):.*", Pattern.MULTILINE);
        assertEquals(keys.matcher(Files.readString(WEB.resolve("_data/i18n/en.yml"))).replaceAll("$1"),
                keys.matcher(Files.readString(WEB.resolve("_data/i18n/de-DE.yml"))).replaceAll("$1"));
    }

    private static String structure(String page) {
        return STRUCTURE.matcher(page.replace("/de-de", "")).results().map(result -> result.group())
                .collect(Collectors.joining("\n"));
    }
}
