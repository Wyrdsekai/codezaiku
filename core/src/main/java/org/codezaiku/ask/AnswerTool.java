package org.codezaiku.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.redact.Redactor;
import org.codezaiku.review.QuoteInFile;
import org.codezaiku.review.WorkingTreeChange;
import org.codezaiku.tools.Tool;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a question about the code is answered ({@code codezaiku ask}): through one tool, as a review reports a finding. The answer is
 * plain sentences, each that rests on code carrying the numbers of its citations; each citation is a file and the code it rests on,
 * QUOTED, never a line number. The harness places each quote in the file it names ({@link QuoteInFile}) and writes the lines: in the
 * file's text as the model was shown it, redacted by the redaction that keeps the file's lines, so the lines are the file's own, and the
 * code printed with each citation is cut from that same text: nothing unredacted is placed on or printed. A quote found nowhere in that file,
 * in a file that is not there, not in the project, or that cannot be read as a review reads a new file (a plain file, never through a
 * link, within a size and a time limit: {@link WorkingTreeChange#readText}), is no citation: it is listed apart with the reason, and the
 * sentence that leaned on it is marked. Each file is read once for all the citations of an answer. Placed at the call, so the model is
 * told what was not found while it can still quote again, and a job that is ended still says what was placed. The last answer given is
 * the one that stands.
 */
public final class AnswerTool implements Tool {

    public static final String NAME = "answer";

    /** A citation placed: its number, the file, the lines it was found at, the code as the file has it there (redacted), whether git tracks the file. */
    /** {@code tracked}: whether git tracks the file; null when git could not say within its limit. */
    public record Citation(int n, String file, int startLine, int endLine, String snippet, Boolean tracked, List<Integer> alsoAt) { }

    /** A citation that could not be placed, and why. */
    public record Unplaced(int n, String file, String quote, String why) { }

    /** An answer as it stands: its text with each citation's number, unplaced ones marked; the citations placed and those not. */
    public record Answer(String text, List<Citation> citations, List<Unplaced> unplaced) { }

    /** The largest file a quote is placed in: past any source file a model reads whole, short of a data file that would fill the memory. */
    public static final long MAX_FILE_BYTES = 4L * 1024 * 1024;

    /** The longest the reading and placing of an answer's citations may take together; each file's reading has {@link WorkingTreeChange#READ_MILLIS} of it. */
    static final long ANSWER_MILLIS = 30_000;

    /** Of that, the longest the placing of an answer's quotes may take together: a quote not placed by then is said as that. Tests shorten it. */
    public static volatile long PLACE_MILLIS = 10_000;

    private final Function<String, WorkingTreeChange.Text> reader;
    private final Function<String, String> inProject;
    private final Function<Collection<String>, Set<String>> tracked;
    private volatile Answer answer;
    private volatile Consumer<Answer> onAnswer;

    /**
     * {@code inProject}: a path as the model gave it, as a path from the project's root, or null when it lies outside the project;
     * {@code reader}: a file of the project (by that path) as it is, read as a review reads a new file, or why it could not be
     * ({@link WorkingTreeChange#readText}); {@code tracked}: which of these files git tracks.
     */
    public AnswerTool(Function<String, String> inProject, Function<String, WorkingTreeChange.Text> reader, Function<Collection<String>, Set<String>> tracked) {
        this.inProject = inProject;
        this.reader = reader;
        this.tracked = tracked;
    }

    /** Why a file could not be read for its lines, in the words of an unplaced citation. */
    static String unread(String why) {
        if (why == null || why.equals(WorkingTreeChange.MISSING)) return "no such file in the project";
        if (why.equals(WorkingTreeChange.NOT_PLAIN)) return "the file is not a plain file (a link, a pipe or a device is not read)";
        if (why.equals(WorkingTreeChange.TOO_LARGE)) return "the file is larger than " + MAX_FILE_BYTES / (1024 * 1024) + " MB, too large to place a quote in";
        if (why.equals(WorkingTreeChange.NOT_TEXT)) return "the file is not text";
        if (why.equals(WorkingTreeChange.NOT_IN_TIME)) return "the file could not be read in time";
        return "the file could not be read (" + why + ")";
    }

    public AnswerTool onAnswer(Consumer<Answer> listener) { this.onAnswer = listener; return this; }

    /** The answer given, null before one is. */
    public Answer answer() { return answer; }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "Give your answer to the question once you have read what it needs: what the code does, and where. Write `answer` in plain "
                + "sentences, and end each sentence that rests on code with the numbers of its citations in brackets, like [1] or [1, 2]. "
                + "In `citations`, numbered in that order from 1, give for each the file (its path from the project's root) and the code "
                + "the sentence rests on, copied exactly from the file: a few whole lines. The harness finds the code in the file and "
                + "writes its lines, so give no line numbers. Answer as far as the code says, and say where the code does not settle "
                + "the question.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode schema = j.createObjectNode().put("type", "object");
        ObjectNode p = schema.putObject("properties");
        p.putObject("answer").put("type", "string")
                .put("description", "The answer in plain sentences; each sentence that rests on code ends with its citations' numbers, like [1].");
        ObjectNode items = p.putObject("citations").put("type", "array")
                .put("description", "The citations, in the order of their numbers: [1] is the first.").putObject("items").put("type", "object");
        ObjectNode ip = items.putObject("properties");
        ip.putObject("file").put("type", "string").put("description", "The file's path from the project's root.");
        ip.putObject("code").put("type", "string").put("description", "The code the claim rests on, copied exactly from the file: a few whole lines.");
        items.putArray("required").add("file").add("code");
        schema.putArray("required").add("answer").add("citations");
        return schema;
    }

    @Override public String execute(JsonNode args) {
        String text = args.path("answer").asText("").strip();
        if (text.isEmpty()) return "ERROR: `answer` is empty. Nothing was recorded: call answer again with your answer in plain sentences.";
        List<String[]> given = new ArrayList<>();   // {file, code}, numbered from 1
        for (JsonNode c : args.path("citations")) {
            String file = c.path("file").asText("").strip(), rel = file.isEmpty() ? null : inProject.apply(file);
            given.add(new String[]{rel == null ? file : rel, c.path("code").asText(""), rel == null && !file.isEmpty() ? "outside" : ""});
        }

        // the places of each quote; a quote found once is placed there, and of several places the one nearest those
        Map<Integer, List<QuoteInFile.Place>> places = new LinkedHashMap<>();
        Map<Integer, String> why = new LinkedHashMap<>(), contents = new LinkedHashMap<>();
        Map<String, WorkingTreeChange.Text> read = new HashMap<>();   // each file once, for all the citations of this answer
        Map<String, QuoteInFile.Index> indexed = new HashMap<>();
        long answerBy = System.nanoTime() + ANSWER_MILLIS * 1_000_000L, placeBy = Long.MIN_VALUE;
        for (int i = 0; i < given.size(); i++) {
            int n = i + 1;
            String file = given.get(i)[0], code = given.get(i)[1];
            if (file.isEmpty() || code.isBlank()) { why.put(n, "no file or no code given"); continue; }
            if (!given.get(i)[2].isEmpty()) { why.put(n, "the file is not in the project"); continue; }
            WorkingTreeChange.Text t = read.computeIfAbsent(file, f -> {
                if (System.nanoTime() >= answerBy) return new WorkingTreeChange.Text(null, WorkingTreeChange.NOT_IN_TIME);
                WorkingTreeChange.Text r = reader.apply(f);
                // as the model was shown it: redacted, by the redaction that keeps the file's lines
                return r == null || r.text() == null ? r : new WorkingTreeChange.Text(Redactor.redact(r.text(), f).text(), null);   // the file's own kind
            });
            String content = t == null ? null : t.text();
            if (content == null) { why.put(n, unread(t == null ? null : t.why())); continue; }
            if (placeBy == Long.MIN_VALUE) placeBy = Math.min(answerBy, System.nanoTime() + PLACE_MILLIS * 1_000_000L);
            List<QuoteInFile.Place> found;
            try {
                QuoteInFile.Index in = indexed.get(file);
                if (in == null) { in = QuoteInFile.index(content, placeBy); indexed.put(file, in); }
                found = QuoteInFile.places(in, code, placeBy);
            } catch (QuoteInFile.OutOfTime e) {
                why.put(n, "the quote could not be placed in time");
                continue;
            }
            if (found.isEmpty()) {
                why.put(n, String.join(" ", code.strip().split("\\s+")).length() < QuoteInFile.MIN_CHARS
                        ? "the quote is too short to say where it is" : "the quote is not in " + file);
                continue;
            }
            places.put(n, found);
            contents.put(n, content);
        }
        Map<Integer, QuoteInFile.Place> chosen = new LinkedHashMap<>();
        for (var e : places.entrySet()) if (e.getValue().size() == 1) chosen.put(e.getKey(), e.getValue().get(0));
        for (var e : places.entrySet()) {
            if (e.getValue().size() == 1) continue;
            String file = given.get(e.getKey() - 1)[0];
            List<Integer> others = new ArrayList<>();
            for (var c : chosen.entrySet()) if (given.get(c.getKey() - 1)[0].equals(file)) others.add(c.getValue().startLine());
            chosen.put(e.getKey(), QuoteInFile.nearest(e.getValue(), others));
        }
        Set<String> files = new LinkedHashSet<>();
        for (int n : chosen.keySet()) files.add(given.get(n - 1)[0]);
        Set<String> isTracked = files.isEmpty() ? Set.of() : tracked.apply(files);   // null: git could not say within its limit

        List<Citation> citations = new ArrayList<>();
        List<Unplaced> unplaced = new ArrayList<>();
        for (int n = 1; n <= given.size(); n++) {
            String file = given.get(n - 1)[0];
            QuoteInFile.Place p = chosen.get(n);
            if (p == null) { unplaced.add(new Unplaced(n, file, Redactor.scrub(given.get(n - 1)[1]), why.getOrDefault(n, "not placed"))); continue; }
            List<Integer> also = new ArrayList<>();
            for (QuoteInFile.Place other : places.get(n)) if (!other.equals(p)) also.add(other.startLine());
            // placed on, and cut from, the one redacted text that keeps the file's lines
            citations.add(new Citation(n, file, p.startLine(), p.endLine(), lines(contents.get(n), p), isTracked == null ? null : isTracked.contains(file), also));
        }
        Answer a = new Answer(marked(text, citations, unplaced), List.copyOf(citations), List.copyOf(unplaced));
        answer = a;
        Consumer<Answer> l = onAnswer;
        if (l != null) l.accept(a);

        StringBuilder said = new StringBuilder("Answer recorded.");
        if (!citations.isEmpty()) {
            said.append(" Placed:");
            for (Citation c : citations) said.append(" [").append(c.n()).append("] ").append(c.file()).append(':').append(c.startLine())
                    .append(c.endLine() > c.startLine() ? "-" + c.endLine() : "").append(';');
        }
        if (!unplaced.isEmpty()) {
            said.append(" Not placed:");
            for (Unplaced u : unplaced) said.append(" [").append(u.n()).append("] ").append(u.why()).append(';');
            said.append(" To place them, call answer again with each quote copied exactly from the file it names.");
        }
        return said.append(" Then call task_done.").toString();
    }

    /** The lines of {@code content} from the place's first to its last. */
    private static String lines(String content, QuoteInFile.Place p) {
        String[] all = content.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = p.startLine(); i <= p.endLine() && i <= all.length; i++) sb.append(all[i - 1].replace("\r", "")).append(i < p.endLine() ? "\n" : "");
        return sb.toString();
    }

    private static final Pattern MARKS = Pattern.compile("\\[(\\d+(?:\\s*,\\s*\\d+)*)\\]");

    /**
     * The answer's text with each citation's number as the model wrote it, and a number that stands for no placed citation marked: "(not
     * found)" for one that could not be placed, "(no such citation)" for a number no citation has.
     */
    static String marked(String text, List<Citation> placed, List<Unplaced> unplaced) {
        Set<Integer> ok = new LinkedHashSet<>(), not = new LinkedHashSet<>();
        for (Citation c : placed) ok.add(c.n());
        for (Unplaced u : unplaced) not.add(u.n());
        Matcher m = MARKS.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            List<String> parts = new ArrayList<>();
            for (String s : m.group(1).split("\\s*,\\s*")) {
                int n = Integer.parseInt(s);
                parts.add(ok.contains(n) ? s : not.contains(n) ? s + " (not found)" : s + " (no such citation)");
            }
            m.appendReplacement(out, Matcher.quoteReplacement("[" + String.join(", ", parts) + "]"));
        }
        m.appendTail(out);
        return out.toString();
    }
}
