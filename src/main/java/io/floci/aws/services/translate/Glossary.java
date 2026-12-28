package io.floci.aws.services.translate;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CsvFields;
import io.floci.aws.core.common.CsvParser;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What a terminology file holds: its languages, the source language first, and one row per term with the text of each
 * language that has one. {@code skipped} counts the terms left out: one with no source text, with no translation, or
 * with a text over Translate's {@value #MAX_TERM_BYTES} bytes.
 */
record Glossary(List<String> languages, List<Map<String, String>> rows, int skipped) {

    static final String CSV = "CSV";
    static final String TSV = "TSV";
    static final String TMX = "TMX";

    private static final int MAX_TERM_BYTES = 200;
    private static final int MAX_TARGET_LANGUAGES = 30;
    private static final String BYTE_ORDER_MARK = "\uFEFF";
    /** The element each element of TMX that a terminology is read from has to be in. */
    private static final Map<String, String> TMX_PARENTS = Map.of("header", "tmx", "body", "tmx", "tu", "body",
            "tuv", "tu", "seg", "tuv");
    /** The model bounds a language code to 2 to 5 characters. */
    private static final Pattern LANGUAGE_CODE = Pattern.compile("[A-Za-z-]{2,5}");

    /** A source text and its translation, both as the file writes them. */
    record Term(String source, String target) {
    }

    static Glossary parse(String format, byte[] file, boolean multiDirectional) {
        String text = decode(file);
        return TMX.equals(format) ? parseTmx(text, multiDirectional)
                : parseSeparated(text, TSV.equals(format) ? '\t' : ',', multiDirectional);
    }

    /**
     * The terms that translate {@code source} into {@code target}, none when the file does not cover that pair. A file
     * that is not {@code multiDirectional} only translates from its first language.
     */
    List<Term> terms(String source, String target, boolean multiDirectional) {
        if (source.equals(target) || !multiDirectional && !source.equals(languages.getFirst())) {
            return List.of();
        }
        return rows.stream()
                .filter(row -> row.containsKey(source) && row.containsKey(target))
                .map(row -> new Term(row.get(source), row.get(target)))
                .toList();
    }

    /** The file these terms make in {@code format}. */
    byte[] write(String format) {
        String text = TMX.equals(format) ? writeTmx() : writeSeparated(TSV.equals(format));
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String decode(byte[] file) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file)).toString();
            return text.startsWith(BYTE_ORDER_MARK) ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw invalid("The terminology file is not encoded in UTF-8.");
        }
    }

    private static Glossary parseSeparated(String text, char separator, boolean multiDirectional) {
        List<List<String>> lines;
        try {
            lines = CsvParser.parseRecords(text, separator);
        } catch (IllegalArgumentException e) {
            throw invalid("The terminology file has a quoted field that is not closed.");
        }
        if (lines.isEmpty()) {
            throw invalid("The terminology file is empty.");
        }
        List<String> languages = lines.getFirst().stream().map(String::strip).toList();
        List<Map<String, String>> rows = new ArrayList<>();
        for (List<String> line : lines.subList(1, lines.size())) {
            Map<String, String> row = new LinkedHashMap<>();
            for (int column = 0; column < Math.min(languages.size(), line.size()); column++) {
                row.put(languages.get(column), line.get(column));
            }
            rows.add(row);
        }
        return of(languages, rows, multiDirectional);
    }

    private static Glossary parseTmx(String text, boolean multiDirectional) {
        List<Map<String, String>> rows = new ArrayList<>();
        String declared = null;
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(text);
            Map<String, String> row = null;
            String language = null;
            StringBuilder segment = null;
            Deque<String> path = new ArrayDeque<>();
            boolean hasHeader = false;
            boolean hasBody = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamReader.START_ELEMENT) {
                    String name = reader.getLocalName();
                    if (!Objects.equals(TMX_PARENTS.getOrDefault(name, path.peek()), path.peek())
                            || path.isEmpty() && !"tmx".equals(name)) {
                        throw invalidTmx();
                    }
                    path.push(name);
                    switch (name) {
                        case "header" -> {
                            hasHeader = true;
                            declared = reader.getAttributeValue(null, "srclang");
                        }
                        case "body" -> hasBody = true;
                        case "tu" -> row = new LinkedHashMap<>();
                        case "tuv" -> language = languageOf(reader);
                        case "seg" -> segment = new StringBuilder();
                        default -> { }
                    }
                } else if (event == XMLStreamReader.CHARACTERS || event == XMLStreamReader.CDATA
                        || event == XMLStreamReader.SPACE) {
                    if (segment != null) {
                        segment.append(reader.getText());
                    }
                } else if (event == XMLStreamReader.END_ELEMENT) {
                    path.pop();
                    if ("seg".equals(reader.getLocalName()) && row != null && language != null && segment != null) {
                        row.put(language, segment.toString());
                        segment = null;
                    } else if ("tu".equals(reader.getLocalName()) && row != null) {
                        rows.add(row);
                        row = null;
                    }
                }
            }
            if (!hasHeader || !hasBody) {
                throw invalidTmx();
            }
        } catch (XMLStreamException e) {
            throw invalidTmx();
        }
        Set<String> languages = new LinkedHashSet<>();
        rows.forEach(row -> languages.addAll(row.keySet()));
        if (declared != null && languages.remove(declared)) {
            List<String> sourceFirst = new ArrayList<>(List.of(declared));
            sourceFirst.addAll(languages);
            return of(sourceFirst, rows, multiDirectional);
        }
        return of(List.copyOf(languages), rows, multiDirectional);
    }

    private static String languageOf(XMLStreamReader reader) {
        String language = reader.getAttributeValue(XMLConstants.XML_NS_URI, "lang");
        return language != null ? language : reader.getAttributeValue(null, "lang");
    }

    private static Glossary of(List<String> languages, List<Map<String, String>> read, boolean multiDirectional) {
        if (languages.size() < 2) {
            throw invalid("The terminology file must have a source language and at least one target language.");
        }
        if (Set.copyOf(languages).size() < languages.size()) {
            throw invalid("The terminology file has a language more than once.");
        }
        for (String language : languages) {
            if (!LANGUAGE_CODE.matcher(language).matches()) {
                throw invalid("The terminology file has a language code that is not valid.");
            }
        }
        if (languages.size() > MAX_TARGET_LANGUAGES + 1) {
            throw new AwsException("LimitExceededException", "A terminology file can have at most "
                    + MAX_TARGET_LANGUAGES + " target languages.", 400);
        }
        List<Map<String, String>> rows = read.stream()
                .map(Glossary::withoutBlanks)
                .filter(row -> row.size() > 1 && (multiDirectional || row.containsKey(languages.getFirst())))
                .filter(row -> row.values().stream()
                        .allMatch(term -> term.getBytes(StandardCharsets.UTF_8).length <= MAX_TERM_BYTES))
                .toList();
        return new Glossary(List.copyOf(languages), rows, read.size() - rows.size());
    }

    private static Map<String, String> withoutBlanks(Map<String, String> row) {
        Map<String, String> filled = new LinkedHashMap<>();
        row.forEach((language, term) -> {
            if (!term.isBlank()) {
                filled.put(language, term.strip());
            }
        });
        return filled;
    }

    private String writeSeparated(boolean tabs) {
        StringBuilder text = new StringBuilder(line(languages, tabs));
        for (Map<String, String> row : rows) {
            text.append(line(languages.stream().map(language -> row.getOrDefault(language, "")).toList(), tabs));
        }
        return text.toString();
    }

    private static String line(List<String> fields, boolean tabs) {
        return fields.stream()
                .map(field -> tabs && field.indexOf('\t') >= 0
                        ? "\"" + field.replace("\"", "\"\"") + "\"" : CsvFields.escape(field))
                .collect(Collectors.joining(tabs ? "\t" : ",", "", "\n"));
    }

    private String writeTmx() {
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?><tmx version=\"1.4\"><header creationtool=\"floci\""
                        + " creationtoolversion=\"1\" datatype=\"PlainText\" segtype=\"phrase\" adminlang=\"en\""
                        + " o-tmf=\"csv\" srclang=\"" + XmlBuilder.escape(languages.getFirst()) + "\"/>")
                .start("body");
        for (Map<String, String> row : rows) {
            xml.start("tu");
            languages.stream().filter(row::containsKey).forEach(language -> xml
                    .raw("<tuv xml:lang=\"" + XmlBuilder.escape(language) + "\">")
                    .elem("seg", XmlBuilder.cleaned(row.get(language)))
                    .end("tuv"));
            xml.end("tu");
        }
        return xml.end("body").end("tmx").build();
    }

    private static AwsException invalidTmx() {
        return invalid("The terminology file is not valid TMX.");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
