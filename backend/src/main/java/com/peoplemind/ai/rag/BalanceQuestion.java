package com.peoplemind.ai.rag;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Deterministic date resolution and hypothetical arithmetic inputs; no model-supplied business numbers. */
record BalanceQuestion(Integer year, Integer days, boolean needsContext, boolean unsupportedLeaveType) {
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(\\d{4})(?!\\d)");
    private static final Pattern DAYS = Pattern.compile(
            "(?:如果|假如|若果|若然|要是|假設)\\s*我?\\s*(?:再|多)?(?:用|放|請|休|攞|拎|申請)"
            + "\\s*(?:咗|了|埋|多)?\\s*([0-9]{1,3}|[零一二兩両三四五六七八九十]{1,3})\\s*個?(?:工作)?[日天]"
            + "|\\bif\\s+i\\s+(?:use|take|book|spend)\\s+(?:another\\s+)?([0-9]{1,3})"
            + "\\s+(?:more\\s+)?(?:working\\s+)?days?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern BALANCE = Pattern.compile(
            "年假|假期|餘額|余额|剩|幾多日|几多日|多少天|\\bbalance\\b|\\bannual\\s+leave\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_LEAVE = Pattern.compile(
            "病假|事假|產假|产假|陪產|陪产|婚假|喪假|丧假|補休|补休|補假|无薪|無薪|育嬰|育婴"
            + "|\\b(?:sick|medical|maternity|paternity|parental|bereavement|unpaid|compensatory|marriage|personal)\\s+leave\\b"
            + "|\\b(?:sick|unpaid)\\s+days?\\b", Pattern.CASE_INSENSITIVE);

    static boolean isWhatIf(String message) {
        return hypotheticalDays(message) != null;
    }

    static BalanceQuestion parse(String message, int currentYear, Integer previousYear) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        Set<Integer> years = new HashSet<>();
        var matches = YEAR.matcher(text);
        while (matches.find()) years.add(Integer.parseInt(matches.group(1)));
        Set<Integer> relative = new HashSet<>();
        if (text.matches("(?s).*(今年|本年|this year|current year).*")) relative.add(currentYear);
        if (text.matches("(?s).*(明年|下年|next year).*")) relative.add(currentYear + 1);
        if (text.matches("(?s).*(去年|上年|舊年|last year|previous year).*")) relative.add(currentYear - 1);
        if (text.contains("前年")) relative.add(currentYear - 2);
        if (text.contains("後年")) relative.add(currentYear + 2);
        years.addAll(relative);
        Integer days = hypotheticalDays(text);
        boolean needsContext = days != null && previousYear == null && !BALANCE.matcher(text).find();
        Integer year = years.size() > 1 ? null : years.stream().findFirst().orElse(
                days != null && previousYear != null ? previousYear : currentYear);
        if (year != null && (year < 2020 || year > 2100)) year = null;
        return new BalanceQuestion(year, days, needsContext, OTHER_LEAVE.matcher(text).find());
    }

    private static Integer hypotheticalDays(String message) {
        var matcher = DAYS.matcher(Normalizer.normalize(message, Normalizer.Form.NFKC));
        if (!matcher.find()) return null;
        String value = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        Integer number;
        if (value.matches("[0-9]+")) {
            number = Integer.parseInt(value);
        } else if (value.contains("十")) {
            String[] pieces = value.split("十", -1);
            Integer tens = pieces.length == 2 && pieces[0].isEmpty() ? 1 : digit(pieces[0]);
            Integer ones = pieces.length == 2 && pieces[1].isEmpty() ? 0
                    : pieces.length == 2 ? digit(pieces[1]) : null;
            number = tens == null || ones == null ? null : tens * 10 + ones;
        } else {
            number = digit(value);
        }
        return number != null && number >= 1 && number <= 366 ? number : null;
    }

    private static Integer digit(String text) {
        if ("兩".equals(text) || "両".equals(text)) return 2;
        int index = text.length() == 1 ? "零一二三四五六七八九".indexOf(text) : -1;
        return index < 0 ? null : index;
    }
}
