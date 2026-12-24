package com.kpi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared validator enforcing Policy 1A (strict single-cycle Excel uploads):
 * The KPI card's selected period is the single source of truth. Any Excel upload
 * containing a cycle different from the selected period, or containing multiple
 * cycles, must be rejected with HTTP 400 before writing anything to the database.
 */
public final class KpiPeriodValidationHelper {

    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(\\d{4})\\s*[-–_]\\s*(\\d{4})");
    private static final Pattern TERM_PATTERN = Pattern.compile("(?:HK|SEMESTER|HOC\\s*KY|HỌC\\s*KỲ|(?<=\\d{4}[-_])S)[_\\s-]*([123])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern QUARTER_YQ_PATTERN = Pattern.compile("(?:QUARTER(?:LY)?[_\\s-]*)?(20\\d{2}|19\\d{2})\\s*[-/_\\s]\\s*(?:QUÝ|QUY|QUARTER|Q)[_\\s-]*([1-4])\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern QUARTER_QY_PATTERN = Pattern.compile("(?:QUARTER(?:LY)?[_\\s-]*|QUÝ\\s*|QUY\\s*|Q\\s*)([1-4])(?:\\s*[-/_]\\s*|\\s+(?:NĂM|NAM)\\s+|\\s+)(20\\d{2}|19\\d{2})\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern MONTH_YMD_PATTERN = Pattern.compile("(?:MONTH(?:LY)?[_\\s-]*)?(20\\d{2}|19\\d{2})\\s*[-/_]\\s*(0?[1-9]|1[0-2])\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MONTH_MY_PATTERN = Pattern.compile("(?:MONTH(?:LY)?[_\\s-]*|THANG\\s*|THÁNG\\s*)?(0?[1-9]|1[0-2])\\s*[-/_]\\s*(20\\d{2}|19\\d{2})\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern SINGLE_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})");

    private KpiPeriodValidationHelper() {
    }

    /**
     * Converts any supported period representation into a canonical comparison key:
     * - Term:        "TERM:2025-2026:HK1"
     * - School year: "SY:2025-2026"
     * - Quarter:     "QUARTER:2026:Q4"
     * - Month:       "MONTH:2026-12"
     * - Calendar yr: "YEAR:2026"
     * - Fallback:    trimmed uppercase string
     */
    public static String canonicalKey(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "";
        }
        String clean = raw.trim();

        Matcher syMatcher = SCHOOL_YEAR_PATTERN.matcher(clean);
        boolean hasSchoolYear = syMatcher.find();
        String schoolYear = hasSchoolYear ? (syMatcher.group(1) + "-" + syMatcher.group(2)) : null;

        Matcher termMatcher = TERM_PATTERN.matcher(clean);
        boolean hasTerm = termMatcher.find();
        String termNum = hasTerm ? termMatcher.group(1) : null;

        if (hasSchoolYear && hasTerm) {
            return "TERM:" + schoolYear + ":HK" + termNum;
        }
        if (hasTerm) {
            Matcher singleYearForTerm = SINGLE_YEAR_PATTERN.matcher(clean);
            if (singleYearForTerm.find()) {
                int y = Integer.parseInt(singleYearForTerm.group(1));
                return "TERM:" + y + "-" + (y + 1) + ":HK" + termNum;
            }
        }
        if (hasSchoolYear) {
            return "SY:" + schoolYear;
        }

        Matcher quarterYqMatcher = QUARTER_YQ_PATTERN.matcher(clean);
        if (quarterYqMatcher.find()) {
            return "QUARTER:" + quarterYqMatcher.group(1) + ":Q" + quarterYqMatcher.group(2);
        }

        Matcher quarterQyMatcher = QUARTER_QY_PATTERN.matcher(clean);
        if (quarterQyMatcher.find()) {
            return "QUARTER:" + quarterQyMatcher.group(2) + ":Q" + quarterQyMatcher.group(1);
        }

        Matcher monthYmdMatcher = MONTH_YMD_PATTERN.matcher(clean);
        if (monthYmdMatcher.find()) {
            int m = Integer.parseInt(monthYmdMatcher.group(2));
            return String.format("MONTH:%s-%02d", monthYmdMatcher.group(1), m);
        }

        Matcher monthMyMatcher = MONTH_MY_PATTERN.matcher(clean);
        if (monthMyMatcher.find()) {
            int m = Integer.parseInt(monthMyMatcher.group(1));
            return String.format("MONTH:%s-%02d", monthMyMatcher.group(2), m);
        }

        Matcher yearMatcher = SINGLE_YEAR_PATTERN.matcher(clean);
        if (yearMatcher.find()) {
            return "YEAR:" + yearMatcher.group(1);
        }

        return clean.toUpperCase(Locale.ROOT);
    }

    /**
     * Formats a period string or canonical key into a human-friendly Vietnamese label.
     */
    public static String formatDisplayLabel(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "";
        }
        String key = canonicalKey(raw);
        if (key.startsWith("TERM:")) {
            String[] parts = key.split(":");
            if (parts.length == 3) {
                return parts[2] + " " + parts[1];
            }
        } else if (key.startsWith("SY:")) {
            return "Năm học " + key.substring(3);
        } else if (key.startsWith("QUARTER:")) {
            String[] parts = key.split(":");
            if (parts.length == 3) {
                String qNum = parts[2].replaceAll("[^1-4]", "");
                return "Quý " + qNum + "/" + parts[1];
            }
        } else if (key.startsWith("MONTH:")) {
            String[] ym = key.substring(6).split("-");
            if (ym.length == 2) {
                return "Tháng " + ym[1] + "/" + ym[0];
            }
        } else if (key.startsWith("YEAR:")) {
            return "Năm " + key.substring(5);
        }
        return raw.trim();
    }

    /**
     * Validates that all parsed period codes from an uploaded Excel file match
     * the single period selected on the KPI card (Policy 1A).
     *
     * @param expectedPeriodParam the {@code period} parameter sent from the KPI card (may be null/blank)
     * @param filePeriodCodes     all period codes discovered in the uploaded Excel file
     * @return a Vietnamese error message if validation fails, or {@code null} if valid
     */
    public static String validateSingleCycle(String expectedPeriodParam, Collection<String> filePeriodCodes) {
        if (filePeriodCodes == null || filePeriodCodes.isEmpty()) {
            return null;
        }

        Map<String, String> foundByKey = new LinkedHashMap<>();
        for (String code : filePeriodCodes) {
            if (code == null || code.trim().isEmpty()) {
                continue;
            }
            String key = canonicalKey(code);
            if (!key.isEmpty()) {
                foundByKey.putIfAbsent(key, formatDisplayLabel(code));
            }
        }

        if (foundByKey.isEmpty()) {
            return null;
        }

        if (expectedPeriodParam != null && !expectedPeriodParam.trim().isEmpty()) {
            String expectedKey = canonicalKey(expectedPeriodParam);
            String expectedLabel = formatDisplayLabel(expectedPeriodParam);

            List<String> mismatchedLabels = new ArrayList<>();
            for (Map.Entry<String, String> entry : foundByKey.entrySet()) {
                if (!entry.getKey().equals(expectedKey)) {
                    mismatchedLabels.add(entry.getValue());
                }
            }

            if (!mismatchedLabels.isEmpty()) {
                if (foundByKey.size() > 1) {
                    return "Tệp Excel chứa dữ liệu của nhiều kỳ ("
                            + String.join(", ", foundByKey.values())
                            + "), trong khi kỳ dữ liệu đang chọn trên thẻ là \""
                            + expectedLabel
                            + "\". Vui lòng chỉ giữ lại dữ liệu của kỳ \""
                            + expectedLabel
                            + "\" trong tệp Excel rồi tải lên lại.";
                }
                return "Kỳ dữ liệu trong tệp Excel ("
                        + mismatchedLabels.get(0)
                        + ") không khớp với kỳ đang chọn trên thẻ ("
                        + expectedLabel
                        + "). Vui lòng chọn đúng kỳ dữ liệu trên thẻ hoặc chỉnh lại tệp Excel.";
            }
        } else if (foundByKey.size() > 1) {
            return "Tệp Excel chứa dữ liệu của nhiều kỳ ("
                    + String.join(", ", foundByKey.values())
                    + "). Mỗi lần tải lên chỉ được phép chứa dữ liệu của 1 kỳ duy nhất.";
        }

        return null;
    }
}
