package com.github.ruediste.p2psync.i18n;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates the texts for Switzerland (de-CH) from those for Germany (de-DE), see
 * {@code doc/ux/terminology/de-CH.md}. Started directly from the source, in the root of
 * the repository:
 *
 * <pre>
 * java i18n/src/main/java/com/github/ruediste/p2psync/i18n/SwissGerman.java
 * </pre>
 *
 * The files are found by their names, see {@link #target}. It therefore must not depend on
 * other classes or libraries.
 */
public class SwissGerman {
    static final Path WORDS = Path.of("doc/ux/terminology/de-CH.md");

    /** A generated file contains this in one of its first lines. */
    private static final String NOTICE = "by SwissGerman.java, do not edit";

    /**
     * What is not text: code, addresses, comments and markup. The same for all kinds of
     * files, as the markup of one does not occur in the texts of the others.
     */
    private static final Pattern PROTECTED = Pattern.compile(String.join("|",
            "(?ms:^```.*?^```$)", // code block
            "`[^`\\n]*`",
            "(?s:<!--.*?-->)",
            "(?s:<(script|style|code|pre)\\b.*?</\\1>)",
            "(?s:\\{\\{.*?}}|\\{%.*?%})", // Liquid
            "(?<=])\\((?!#)[^)\\n]*\\)", // link. Headings are text, so links to them are converted
            "\\{[:#][^}\\n]*}", // attributes of Markdown
            "</?[a-zA-Z][^>]*>",
            "https?://[^\\s<>\"'()„“‚‘]+",
            "(?m:^permalink:.*$)",
            "(?m:^[\\w.-]+ *=)")); // key in a bundle

    /** The attributes of HTML which contain text. */
    private static final Pattern TEXT_ATTRIBUTE = Pattern
            .compile("(?<=\\s(?:alt|title|aria-label|aria-description|placeholder|content)=\")[^\"]*");

    /** These would not be converted. */
    private static final Pattern ESCAPED = Pattern
            .compile("(?i)\\\\u(00df|1e9e|201[89a-f])|&(szlig|[lrbs]dquo|[lrs]squo|sbquo|#\\w+);");

    private static final Pattern PAGE_ADDRESS = Pattern
            .compile("(?<![\\w])/de-de(?=/)|(?<=ruediste\\.github\\.io/p2p-sync)/de-de(?=/)");

    private final Map<Pattern, String> words = new LinkedHashMap<>();

    /** @param words for Germany to those for Switzerland */
    SwissGerman(Map<String, String> words) {
        words.forEach((from, to) -> {
            add(from, to);
            add(capitalize(from), capitalize(to));
        });
    }

    private void add(String from, String to) {
        words.put(Pattern.compile("(?<![\\p{L}\\d])" + Pattern.quote(from) + "(?![\\p{L}\\d])"), to);
    }

    private static String capitalize(String text) {
        return text.substring(0, 1).toUpperCase() + text.substring(1);
    }

    static void main(String[] args) throws IOException {
        Path root = Path.of("");
        if (!Files.exists(root.resolve(WORDS)))
            throw new IllegalStateException("Start this in the root of the repository");
        for (var entry : outdated(root).entrySet()) {
            Path file = root.resolve(entry.getKey());
            if (entry.getValue() == null) {
                Files.delete(file);
                System.out.println("Deleted " + entry.getKey());
            } else {
                Files.createDirectories(file.getParent());
                Files.writeString(file, entry.getValue());
                System.out.println("Updated " + entry.getKey());
            }
        }
    }

    /**
     * The files which have to be changed, relative to the root, with their new content.
     * {@code null} if the file has to be deleted, as there is no file for Germany anymore.
     */
    static Map<Path, String> outdated(Path root) throws IOException {
        var generator = new SwissGerman(readWords(Files.readString(root.resolve(WORDS))));
        var generated = new TreeMap<Path, String>();
        var existing = new TreeMap<Path, String>();
        for (String directory : new String[] { "web", "core/src/main/resources", "desktop/src/main/resources",
                "android/app/src/main/res" }) {
            if (!Files.isDirectory(root.resolve(directory)))
                continue;
            Files.walkFileTree(root.resolve(directory), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Path path = root.relativize(file);
                    String name = path.toString().replace('\\', '/');
                    String target = target(name);
                    if (target != null)
                        generated.put(Path.of(target), generator.convertFile(name, Files.readString(file)));
                    else if (name.matches(".*(de-ch|de-CH|de_CH|de-rCH).*\\.(md|yml|properties|xml)")) {
                        String content = Files.readString(file);
                        if (content.lines().limit(3).anyMatch(line -> line.contains(NOTICE)))
                            existing.put(path, content);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        var result = new TreeMap<Path, String>();
        for (var entry : generated.entrySet())
            if (!entry.getValue().equals(existing.remove(entry.getKey())))
                result.put(entry.getKey(), entry.getValue());
        existing.keySet().forEach(path -> result.put(path, null));
        return result;
    }

    /** @return the file to generate from this one, or {@code null} if it is not for Germany */
    static String target(String name) {
        if (name.matches("web/de-de/.*\\.(md|html)"))
            return name.replace("/de-de/", "/de-ch/");
        if (name.matches("web/_data/.*de-DE\\.yml"))
            return name.replace("de-DE.yml", "de-CH.yml");
        if (name.matches(".*/values-de/[^/]+\\.xml"))
            return name.replace("/values-de/", "/values-de-rCH/");
        if (name.endsWith("_de.properties"))
            return name.replace("_de.properties", "_de_CH.properties");
        return null;
    }

    /** The first table below the heading "Words". */
    static Map<String, String> readWords(String markdown) {
        var result = new LinkedHashMap<String, String>();
        markdown.substring(markdown.indexOf("\n## Words\n")).lines().dropWhile(line -> !line.startsWith("|"))
                .takeWhile(line -> line.startsWith("|")).skip(2).forEach(line -> {
                    String[] cells = line.split("\\|");
                    result.put(cells[1].strip(), cells[2].strip());
                });
        return result;
    }

    String convertFile(String name, String content) {
        String text;
        try {
            text = convert(content);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + ", " + e.getMessage(), e);
        }
        String notice = "Generated from " + name + " " + NOTICE;
        if (name.endsWith(".xml"))
            return text.replaceFirst("\\A(<\\?xml.*?\\?>\\n)?",
                    "$1" + Matcher.quoteReplacement("<!-- " + notice + " -->\n"));
        if (name.startsWith("web/"))
            text = PAGE_ADDRESS.matcher(text).replaceAll("/de-ch");
        if (name.endsWith(".md") || name.endsWith(".html")) {
            if (!text.startsWith("---\n"))
                throw new IllegalArgumentException(name + " has no front matter");
            return "---\n# " + notice + text.substring(3);
        }
        return "# " + notice + "\n" + text;
    }

    /**
     * Converts the text, but not the parts which are {@link #PROTECTED}.
     *
     * @throws IllegalArgumentException
     *             if the quotation marks are not those used in Germany, or not in pairs
     */
    String convert(String content) {
        Matcher escaped = ESCAPED.matcher(content);
        if (escaped.find())
            throw error(content, escaped.start(), "write the character instead of " + escaped.group());
        var result = new StringBuilder();
        var quotes = new Quotes(content);
        int position = 0;
        Matcher matcher = PROTECTED.matcher(content);
        while (matcher.find()) {
            result.append(convertText(content, position, matcher.start(), quotes));
            position = matcher.start();
            if (matcher.group().startsWith("<") && matcher.group(1) == null) {
                Matcher attribute = TEXT_ATTRIBUTE.matcher(matcher.group());
                while (attribute.find()) {
                    int start = matcher.start() + attribute.start();
                    result.append(content, position, start);
                    position = matcher.start() + attribute.end();
                    var own = new Quotes(content);
                    result.append(convertText(content, start, position, own));
                    own.end(position);
                }
            }
            result.append(content, position, matcher.end());
            position = matcher.end();
        }
        result.append(convertText(content, position, content.length(), quotes));
        quotes.end(content.length());
        return result.toString();
    }

    private String convertText(String content, int start, int end, Quotes quotes) {
        var converted = new StringBuilder();
        for (int i = start; i < end; i++) {
            char c = content.charAt(i);
            switch (c) {
            case 'ß' -> converted.append("ss");
            case 'ẞ' -> converted.append("SS");
            default -> converted.append(quotes.convert(c, i));
            }
        }
        String result = converted.toString();
        for (var word : words.entrySet())
            result = word.getKey().matcher(result).replaceAll(Matcher.quoteReplacement(word.getValue()));
        return result;
    }

    private static IllegalArgumentException error(String content, int position, String message) {
        return new IllegalArgumentException(
                "line " + (1 + content.substring(0, position).chars().filter(c -> c == '\n').count()) + ": " + message);
    }

    /** Converts the quotation marks, which can have protected parts between them. */
    private static class Quotes {
        final String content;
        /** Where the quotation starts, otherwise -1. */
        int outer = -1, inner = -1;

        Quotes(String content) {
            this.content = content;
        }

        char convert(char c, int position) {
            switch (c) {
            case '„':
                check(outer < 0, position);
                outer = position;
                return '«';
            case '“':
                check(outer >= 0 && inner < 0, position);
                outer = -1;
                return '»';
            case '‚':
                check(inner < 0, position);
                inner = position;
                return '‹';
            case '‘':
                check(inner >= 0, position);
                inner = -1;
                return '›';
            case '”', '«', '»', '‹', '›':
                check(false, position);
            default:
                return c;
            }
        }

        private void check(boolean condition, int position) {
            if (!condition)
                throw error(content, position, "only use „…“, and ‚…‘ within them. The mark before this one could be wrong");
        }

        void end(int position) {
            check(outer < 0 && inner < 0, Math.max(outer, inner) < 0 ? position : Math.max(outer, inner));
        }
    }
}
