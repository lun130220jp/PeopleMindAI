package com.peoplemind.ai.report;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Report Validator: deterministic checks of the Report Writer's structured summary after
 * the JSON schema check. Rules (ADR-018):
 * <ol>
 *   <li>Text may contain only known placeholders; no literal numbers at all - any Unicode number (digits, ①, Ⅻ), %, ‰,
 *       Chinese numerals (a run, a counting word, 壹貳 forms, 一半), 百分之 or English number words - so a fabricated number cannot
 *       reach a report.</li>
 *   <li>Every numeric placeholder used in the text is listed in metricReferences, and every listed value equals
 *       the snapshot value exactly (numeric reconciliation).</li>
 *   <li>No causal speculation (R06: the report describes changes, it does not guess why).</li>
 *   <li>Department attribution is bound to the snapshot: a department figure ({@code dept.IT.*},
 *       {@code <metric>.topIncrease.change}) must appear in the same sentence as its department placeholder
 *       ({@code dept.IT.name}, {@code <metric>.topIncrease.department}), and no department may be named literally
 *       ("IT 部門", "財務部門", "Finance department") - otherwise a correct number could be attached to the wrong
 *       department.</li>
 *   <li>At least one metric is cited.</li>
 *   <li>Direction words next to a change placeholder ("增加 {{x.change}}") match the sign of the snapshot value.</li>
 * </ol>
 * Error strings are stable codes, optionally with a snapshot placeholder key (never a key or text supplied by the
 * writer), so they can be returned to the agent for one repair attempt and logged safely. Known limit: department
 * attribution is checked per text item, so an item naming two departments could still swap their figures (ADR-018).
 */
public final class ReportSummaryValidator {

    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z0-9_.\\-]{1,80})\\}\\}");
    /** Any Unicode number (digits, ①, ², Ⅻ, 〇 ...) and percent / per-mille signs. */
    private static final Pattern DIGIT = Pattern.compile("[\\p{N}%％‰]");
    private static final String CJK_NUMERAL = "[零〇一二兩两三四五六七八九十百千萬万億亿]";
    /** Financial numerals that are never part of an everyday word (參 / 陸 / 伍 / 拾 are: 參考, 陸續, 隊伍, 收拾). */
    private static final String FINANCIAL_ONLY = "[壹貳贰叁肆柒捌玖佰仟]";
    private static final String NUMERAL = "[零〇一二兩两三四五六七八九十百千萬万億亿壹貳贰叁肆柒捌玖佰仟]";
    /** 參 / 陸 / 伍 / 拾 count only next to another financial numeral: 參拾, 伍佰, 拾壹 (not 隊伍人數, 統一參考). */
    private static final String AMBIGUOUS = "[參参陸陆伍拾]";
    private static final String FINANCIAL = "[參参陸陆伍拾壹貳贰叁肆柒捌玖佰仟]";
    private static final String NUMBER_END = "(?=\\s*([，。、；：,.;:！!？?）)]|$))";
    private static final Pattern CJK_NUMBER = Pattern.compile("百分之|千分之|一半|半數|半数|" + FINANCIAL_ONLY + "|"
            + AMBIGUOUS + "(?=" + FINANCIAL + "|[萬万億亿])|(?<=" + FINANCIAL + ")" + AMBIGUOUS + "|"
            // a numeral with a counting word: 三人, 一成, 兩倍
            + NUMERAL + "+\\s*(個|个|人|名|位|日|天|成|倍|週|周|月|年|宗|次|項|项|間|间|元|圓|圆|%)|"
            // a run of numerals: 十二, 一百二十, 一千萬
            + NUMERAL + "{2,}|"
            // a bare numeral before punctuation or the end: 多出十， (一 only after a quantity verb: 統一。 唯一，)
            + "[零〇二兩两三四五六七八九十百千萬万億亿]" + NUMBER_END + "|"
            + "(?<=[多少出達达為为至了加增減减降升])一" + NUMBER_END);
    /** Common words that contain a run of numerals but no figure (千萬 only as "by all means": 千萬不要). */
    private static final Pattern CJK_NUMBER_WORDS = Pattern.compile("萬一|万一|一一|三三兩兩|三三两两|"
            + "(千萬|千万)(?=\\s*(不|別|别|要|勿|莫))");
    private static final Pattern EN_NUMBER = Pattern.compile("(?i)\\b(zero|one|two|three|four|five|six|seven|eight|"
            + "nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|"
            + "forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|billion|dozen|percent|half|double|"
            + "twice|triple)\\b");
    private static final Pattern CAUSAL = Pattern.compile("(?i)因為|因为|由於|由于|原因|導致|导致|歸因|归因|所以|因此|故此|"
            + "由此|源於|源于|歸功|归功|帶動|带动|受[^，。,.]{0,8}(影響|影响)|"
            + "\\bbecause\\b|\\bdue to\\b|\\bcaused\\b|\\bcauses\\b|\\bdriven by\\b|\\bas a result\\b|"
            + "\\battributed\\b|\\bowing to\\b|\\bled to\\b|\\bresult of\\b|\\bthanks to\\b");
    /** Direction words right before a change placeholder must match the sign of the snapshot value. */
    private static final Pattern UP_WORD = Pattern.compile("(?i)(增加|增長|增长|上升|上漲|上涨|增多|多了|多出|"
            + "\\bincrease[sd]?\\b|\\brose\\b|\\brise\\b|\\bgrew\\b|\\bup\\b)[^，。,.;；]{0,6}$");
    private static final Pattern DOWN_WORD = Pattern.compile("(?i)(減少|减少|下降|下跌|回落|少了|減至|减至|"
            + "\\bdecrease[sd]?\\b|\\bfell\\b|\\bfall\\b|\\bdeclined?\\b|\\bdropped\\b|\\bdown\\b)"
            + "[^，。,.;；]{0,6}$");
    private static final Pattern CHANGE_KEY = Pattern.compile("^(.+\\.(change|changePct)|headcountGrowth)$");

    private static final Pattern TOP_CHANGE = Pattern.compile("^([A-Za-z]+)\\.(topIncrease|topDecrease)\\.change$");
    private static final Pattern DEPT_FIGURE = Pattern.compile("^dept\\.([A-Za-z0-9_\\-]+)\\.(?!name$).+$");
    /**
     * "<CJK word>部門" or a short form "<CJK word>部" ("財務部", "人力資源部") typed literally; generic words ("各部門",
     * "增幅最多的部門", "全部", "內部") are allowed, and "部分 / 部署 / 部件 ..." are not department words.
     */
    private static final Pattern CJK_DEPARTMENT = Pattern.compile(
            "(\\p{IsHan}{1,6})\\s*(部門|部门|部(?![分份門门署件位隊队落屬属]))");
    private static final Set<String> GENERIC_DEPARTMENT_WORDS = Set.of("各", "全", "所有", "個別", "个别", "其他", "多個",
            "多个", "該", "该", "每個", "每个", "部分", "不同", "相關", "相关", "本", "各個", "各个", "全體", "全体", "一些",
            "主要", "個", "个", "以下", "下列", "上述", "有關", "有关", "兩個", "两个", "其餘", "其余",
            // "全部 / 內部 / 外部 / 局部 / 細部 / 總部 / 幹部 ..." contain 部 but name no department
            "內", "内", "外", "局", "細", "细", "總", "总", "幹", "干", "東", "东", "西", "南", "北", "中", "頭", "头",
            "面", "底", "頂", "顶", "腹", "胸", "背",
            // "...最多的部門", "{{a}} 及 {{b}} 部門": a description or a placeholder name, not a literal name
            "的", "之", "與", "与", "和", "及", "或");
    private static final Pattern ASCII_DEPARTMENT_SUFFIX = Pattern.compile("(?i)^\\s*(部門|部门|部|department|dept|team)");

    private ReportSummaryValidator() {
    }

    public record Rendered(String headline, List<String> keyFindings, List<String> risks) {
    }

    /** Returns the violation codes (empty = valid). */
    public static List<String> validate(JsonNode summary, ReportFacts facts) {
        Set<String> errors = new LinkedHashSet<>();
        Set<String> used = new LinkedHashSet<>();
        for (String text : texts(summary)) {
            checkText(text, facts, used, errors);
        }
        checkDepartments(summary, facts, errors);
        Map<String, JsonNode> refs = new LinkedHashMap<>();
        for (JsonNode r : summary.path("metricReferences")) {
            String key = r.path("key").asString("");
            ReportFacts.Fact fact = facts.get(key);
            // only snapshot keys are echoed in error codes (audit, repair prompt), never a caller-supplied string
            String echo = fact == null ? "" : ":" + key;
            if (refs.put(key, r.path("value")) != null) {
                errors.add("DUPLICATE_METRIC_REFERENCE" + echo);
            }
            if (fact == null || !fact.numeric()) {
                errors.add("UNKNOWN_METRIC_REFERENCE" + echo);
                continue;
            }
            if (!sameValue(fact.value(), r.path("value"))) {
                errors.add("METRIC_MISMATCH:" + key);
            }
        }
        boolean anyMetric = false;
        for (String key : used) {
            ReportFacts.Fact fact = facts.get(key);
            if (fact != null && fact.numeric()) {
                anyMetric = true;
                if (!refs.containsKey(key)) {
                    errors.add("UNREFERENCED_METRIC:" + key);
                }
            }
        }
        if (!anyMetric) {
            errors.add("NO_METRICS_CITED");
        }
        return List.copyOf(errors);
    }

    private static void checkText(String text, ReportFacts facts, Set<String> used, Set<String> errors) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String key = m.group(1);
            ReportFacts.Fact fact = facts.get(key);
            if (fact == null) {
                errors.add("UNKNOWN_PLACEHOLDER");
            } else {
                used.add(key);
                checkDirection(text.substring(last, m.start()), key, fact, errors);
            }
            rest.append(text, last, m.start()).append(' ');
            last = m.end();
        }
        rest.append(text.substring(last));
        String plain = rest.toString();
        if (plain.indexOf('{') >= 0 || plain.indexOf('}') >= 0) {
            errors.add("MALFORMED_PLACEHOLDER");
        }
        String numberText = CJK_NUMBER_WORDS.matcher(plain).replaceAll(" ");
        if (DIGIT.matcher(numberText).find() || CJK_NUMBER.matcher(numberText).find()
                || EN_NUMBER.matcher(numberText).find()) {
            errors.add("LITERAL_NUMBER");
        }
        if (CAUSAL.matcher(plain).find()) {
            errors.add("CAUSAL_SPECULATION");
        }
    }

    /**
     * "增加 {{x.change}}" must not render as "增加 -3": an up word in the text right before a change placeholder needs a
     * positive snapshot value, and a down word is never allowed there (the value renders signed). N/A values carry no
     * direction.
     */
    private static void checkDirection(String before, String key, ReportFacts.Fact fact, Set<String> errors) {
        if (!CHANGE_KEY.matcher(key).matches() || fact.value() == null) {
            return;
        }
        int sign = fact.value().signum();
        // the placeholder renders signed (+8 / -3): an up word needs a positive value, and a down word is always
        // wrong ("減少 +3" contradicts, "減少 -3" is a double negative)
        if ((UP_WORD.matcher(before).find() && sign <= 0) || DOWN_WORD.matcher(before).find()) {
            errors.add("DIRECTION_MISMATCH:" + key);
        }
    }

    private static void checkDepartments(JsonNode summary, ReportFacts facts, Set<String> errors) {
        Map<String, Boolean> terms = new java.util.LinkedHashMap<>(); // term -> is a full name
        for (Map.Entry<String, ReportFacts.Fact> e : facts.all().entrySet()) {
            if (e.getKey().startsWith("dept.") && e.getKey().endsWith(".name")) {
                terms.putIfAbsent(e.getKey().substring(5, e.getKey().length() - 5), false); // department code
                String name = e.getValue().rendered() == null ? "" : e.getValue().rendered().strip();
                // a rendered name that is also a code (IT / HR) keeps the code rule, so "HR 月報" stays allowed
                if (name.length() >= 3 || (!name.isEmpty() && !name.chars().allMatch(c -> c < 128))) {
                    terms.put(name, true);
                }
            }
        }
        for (String text : texts(summary)) {
            Set<String> keys = new HashSet<>();
            Matcher m = PLACEHOLDER.matcher(text);
            while (m.find()) {
                keys.add(m.group(1));
            }
            for (String key : keys) {
                if (facts.get(key) == null) {
                    continue; // already UNKNOWN_PLACEHOLDER; never echo a key the writer made up
                }
                Matcher top = TOP_CHANGE.matcher(key);
                if (top.matches() && !keys.contains(top.group(1) + "." + top.group(2) + ".department")) {
                    errors.add("DEPARTMENT_NOT_NAMED:" + key);
                }
                Matcher dept = DEPT_FIGURE.matcher(key);
                if (dept.matches() && !keys.contains("dept." + dept.group(1) + ".name")) {
                    errors.add("DEPARTMENT_NOT_NAMED:" + key);
                }
            }
            String plain = PLACEHOLDER.matcher(text).replaceAll(" ");
            if (literalDepartment(plain, terms)) {
                errors.add("LITERAL_DEPARTMENT");
            }
        }
    }

    private static boolean literalDepartment(String plain, Map<String, Boolean> terms) {
        String lower = plain.toLowerCase(java.util.Locale.ROOT);
        for (Map.Entry<String, Boolean> term : terms.entrySet()) {
            String t = term.getKey().toLowerCase(java.util.Locale.ROOT);
            // a full department name ("Finance", "Operations", "資訊科技部") is a name wherever it appears; a code
            // ("IT", "HR", "OPS") only when followed by a department word, so "HR 月報" stays allowed
            boolean fullName = term.getValue();
            int from = 0;
            for (int i = lower.indexOf(t, from); i >= 0; i = lower.indexOf(t, from)) {
                from = i + 1;
                int end = i + t.length();
                boolean asciiTerm = t.chars().allMatch(c -> c < 128);
                boolean wordStart = !asciiTerm || i == 0 || !isAsciiAlnum(lower.charAt(i - 1));
                boolean wordEnd = !asciiTerm || end == lower.length() || !isAsciiAlnum(lower.charAt(end));
                if (wordStart && wordEnd
                        && (fullName || ASCII_DEPARTMENT_SUFFIX.matcher(lower.substring(end)).find())) {
                    return true;
                }
            }
        }
        Matcher cjk = CJK_DEPARTMENT.matcher(plain);
        while (cjk.find()) {
            String word = cjk.group(1);
            boolean generic = false;
            for (int cut = 0; cut < word.length() && !generic; cut++) {
                generic = GENERIC_DEPARTMENT_WORDS.contains(word.substring(cut));
            }
            if (!generic) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAsciiAlnum(char c) {
        return c < 128 && Character.isLetterOrDigit(c);
    }

    private static boolean sameValue(BigDecimal expected, JsonNode actual) {
        if (expected == null) {
            return actual == null || actual.isNull();
        }
        return actual != null && actual.isNumber() && actual.decimalValue().compareTo(expected) == 0;
    }

    private static List<String> texts(JsonNode summary) {
        List<String> out = new ArrayList<>();
        out.add(summary.path("headline").asString(""));
        summary.path("keyFindings").forEach(n -> out.add(n.asString("")));
        summary.path("risks").forEach(n -> out.add(n.asString("")));
        return out;
    }

    /** Substitutes the placeholders of a validated summary with the snapshot facts. */
    public static Rendered render(JsonNode summary, ReportFacts facts) {
        List<String> findings = new ArrayList<>();
        summary.path("keyFindings").forEach(n -> findings.add(render(n.asString(""), facts)));
        List<String> risks = new ArrayList<>();
        summary.path("risks").forEach(n -> risks.add(render(n.asString(""), facts)));
        return new Rendered(render(summary.path("headline").asString(""), facts), findings, risks);
    }

    static String render(String text, ReportFacts facts) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            ReportFacts.Fact f = facts.get(m.group(1));
            if (f == null) {
                throw new IllegalStateException("unvalidated placeholder");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(f.rendered()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Placeholder keys used anywhere in the summary text (for tests and the trace). */
    static Set<String> placeholders(JsonNode summary) {
        Set<String> out = new HashSet<>();
        for (String t : texts(summary)) {
            Matcher m = PLACEHOLDER.matcher(t);
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }
}
