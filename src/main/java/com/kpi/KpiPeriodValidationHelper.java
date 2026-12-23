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
    private static final Pattern TERM_PATTERN = Pattern.compile("(?:HK|SEMESTER|HOC\\s*KY|HỌC\\s*KỲ)[_\\s-]*([123])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern SINGLE_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})");

    private KpiPeriodValidationHelper() {
    }

    /**
     * Converts any supported period representation into a canonical comparison key:
     * - Term:        "TERM:2025-2026:HK1"
     * - School year: "SY:2025-2026"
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
        if (hasSchoolYear) {
            return "SY:" + schoolYear;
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
