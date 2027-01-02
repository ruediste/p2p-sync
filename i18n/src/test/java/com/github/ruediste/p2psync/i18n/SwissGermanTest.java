package com.github.ruediste.p2psync.i18n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SwissGermanTest {
    private final SwissGerman generator = new SwissGerman(Map.of("innerhalb von", "innert"));

    /**
     * Verifies that the committed files for Switzerland match those for Germany, by
     * generating them again.
     */
    @Test
    void generatedFilesAreUpToDate() throws IOException {
        assertEquals(Set.of(), SwissGerman.outdated(Path.of("..")).keySet(),
                "Run java i18n/src/main/java/com/github/ruediste/p2psync/i18n/SwissGerman.java in the root of the repository");
    }

    /** Converts sentences, and compares them with the expected ones. */
    @Test
    void textIsConverted() {
        assertConverted("«Gruss» GROSS, Grösse", "„Gruß“ GROẞ, Größe");
        assertConverted("«Wähle ‹Gerät› aus»", "„Wähle ‚Gerät‘ aus“");
        assertConverted("Innert 30 Tagen, innert einer Woche", "Innerhalb von 30 Tagen, innerhalb von einer Woche");
        assertConverted("ausserhalb von", "außerhalb von");
    }

    /**
     * Converts texts with code, addresses and markup in each of the formats. Verifies that
     * only the texts are changed, including those in attributes.
     */
    @Test
    void markupIsNotChanged() {
        assertConverted("`Maß „` gross", "`Maß „` groß");
        assertConverted("```bash\necho „ß\n```\ngross", "```bash\necho „ß\n```\ngroß");
        assertConverted("«[Gruss](https://a.ch/ß)» https://a.ch/ß, [hier](#grösse)",
                "„[Gruß](https://a.ch/ß)“ https://a.ch/ß, [hier](#größe)");
        assertConverted("[Gruss]({{ '/ß' | relative_url }}){: .ß}", "[Gruß]({{ '/ß' | relative_url }}){: .ß}");
        assertConverted("<img src=\"ß.png\" alt=\"«Gruss»\"><b class=\"ß\">Gruss</b>",
                "<img src=\"ß.png\" alt=\"„Gruß“\"><b class=\"ß\">Gruß</b>");
        assertConverted("<script>'ß'</script><!-- ß -->", "<script>'ß'</script><!-- ß -->");
        assertConverted("<string name=\"a\">\\'%1$s\\' ist zu gross</string>",
                "<string name=\"a\">\\'%1$s\\' ist zu groß</string>");
        assertConverted("a.b=«{0}» ist '''gross''' \\\n  und gross", "a.b=„{0}“ ist '''groß''' \\\n  und groß");
    }

    /**
     * Texts which would be converted in a wrong way or not at all. Verifies that they are
     * refused, and that the message contains the line.
     */
    @Test
    void wrongTextsAreRefused() {
        for (String text : new String[] { "„a", "a“", "„a”", "„a „b“", "«a»", "„‚a“", "Gr\\u00f6\\u00dfe", "&bdquo;a",
                "<img alt=\"„a\">“" }) {
            var exception = assertThrows(IllegalArgumentException.class, () -> generator.convert("\n" + text), text);
            assertTrue(exception.getMessage().startsWith("line 2: "), exception.getMessage());
        }
    }

    /**
     * Creates one file of each kind and an obsolete one in an empty repository. Verifies
     * the names and contents of the generated files, and that nothing is left to do once
     * they are written.
     */
    @Test
    void filesAreGenerated(@TempDir Path root) throws IOException {
        write(root, SwissGerman.WORDS.toString(), "# A\n\n## Words\n\nText\n\n| de-DE | de-CH |\n| --- | --- |\n| Rad | Velo |\n\n| No | No |\n");
        write(root, "web/de-de/a.md", "---\npermalink: /de-de/a\n---\nRad ({{ '/de-de/b' | relative_url }}, [c](https://ruediste.github.io/p2p-sync/de-de/c), [d](https://example.com/de-de/d))\n");
        write(root, "web/a.md", "---\n---\nß\n");
        write(root, "web/_data/i18n/de-DE.yml", "a: groß\n");
        write(root, "android/app/src/main/res/values-de/strings.xml", "<?xml version=\"1.0\"?>\n<resources/>\n");
        write(root, "desktop/src/main/resources/a/Texts_de.properties", "a=groß\n");
        write(root, "web/de-ch/old.md", "---\n# Generated from web/de-de/old.md by SwissGerman.java, do not edit\n---\n");

        var files = SwissGerman.outdated(root);
        assertEquals(5, files.size());
        assertNull(files.get(Path.of("web/de-ch/old.md")));
        assertEquals("---\n# Generated from web/de-de/a.md by SwissGerman.java, do not edit\npermalink: /de-ch/a\n---\n"
                + "Velo ({{ '/de-ch/b' | relative_url }}, [c](https://ruediste.github.io/p2p-sync/de-ch/c), [d](https://example.com/de-de/d))\n",
                files.get(Path.of("web/de-ch/a.md")));
        assertEquals("# Generated from web/_data/i18n/de-DE.yml by SwissGerman.java, do not edit\na: gross\n",
                files.get(Path.of("web/_data/i18n/de-CH.yml")));
        assertEquals("<?xml version=\"1.0\"?>\n<!-- Generated from android/app/src/main/res/values-de/strings.xml "
                + "by SwissGerman.java, do not edit -->\n<resources/>\n",
                files.get(Path.of("android/app/src/main/res/values-de-rCH/strings.xml")));
        assertEquals("# Generated from desktop/src/main/resources/a/Texts_de.properties by SwissGerman.java, do not edit\na=gross\n",
                files.get(Path.of("desktop/src/main/resources/a/Texts_de_CH.properties")));

        Files.delete(root.resolve("web/de-ch/old.md"));
        files.remove(Path.of("web/de-ch/old.md"));
        for (var file : files.entrySet())
            write(root, file.getKey().toString(), file.getValue());
        assertEquals(Map.of(), SwissGerman.outdated(root));
    }

    private void assertConverted(String expected, String text) {
        assertEquals(expected, generator.convert(text));
    }

    private static void write(Path root, String name, String content) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
