package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiH408Controller - REST endpoints for Alumni Survey Responses & KPI H4.08
 * "Tỷ lệ SV có việc làm sau 12 tháng tốt nghiệp"
 *
 * Data model:
 *  - dbo.alumni_responses: Shared, privacy-safe alumni survey responses table
 *    (excludes Email Address, Email, Phone Number, and Date of Birth; retains SID).
 *    Ready for both Excel/CSV upload now and S-Link survey sync in the future.
 *  - dbo.kpi_h408_employment_summary: Per-period aggregated KPI H4.08 summary.
 *
 * Calculation rules:
 *  - Deduplicate by normalized SID: keep only the latest submission (by Timestamp,
 *    tie-breaking by later row order) and ignore older duplicates.
 *  - Column "Thời gian tìm được việc làm sau tốt nghiệp" (handles typos like "tím"):
 *    - Exclude "Trên 12 tháng" and blank values from the numerator.
 *    - H4.08 (%) = employed_within_12m_count / total_unique_responders * 100.
 */
@RestController
@RequestMapping({"/api/kpi/h408", "/kpi/h408"})
public class KpiH408Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiH408Controller.class);
    // Feature flag: set to true to re-enable the legacy 18-column alumni survey template by default
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx";
    private static final DateTimeFormatter DISPLAY_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final List<DateTimeFormatter> PARSE_DT_FMTS = List.of(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd H:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss"),
        DateTimeFormatter.ofPattern("d/M/yyyy H:mm:ss"),
        DateTimeFormatter.ofPattern("M/d/yyyy H:mm:ss"),
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    );

    private static final List<DateTimeFormatter> PARSE_DATE_FMTS = List.of(
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("M/d/yyyy")
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void init() {
        // Tables dbo.alumni_responses and dbo.kpi_h408_employment_summary are managed via migration V78.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private static class AlumniRow {
        int rowOrder;
        LocalDateTime submittedAt;
        String sidRaw;
        String sidNormalized;
        boolean isLatestBySid = true;
        String gender;
        String educationLevel;
        String major;
        String graduationYear;
        String trainingMode;
        String campus;
        String employmentStatus;
        String timeToEmployment;
        String timeToEmploymentCode = "BLANK";
        String jobSource;
        String monthlyIncome;
        String employerType;
        String jobRelevance;
        String knowledgeUsefulness;
        String knowledgeUsefulness2;
        String ratingsJson;
        BigDecimal avgSatisfactionScore;
        String mostSatisfiedFeedback;
        String improvementFeedback;
        String otherSuggestions;
    }

    private PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            String yr = String.valueOf(Year.now().getValue());
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String clean = candidate.trim();
        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (syMatcher.find()) {
            String sy = syMatcher.group(1) + "-" + syMatcher.group(2);
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        Matcher yrMatcher = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yrMatcher.find()) {
            String yr = yrMatcher.group(1);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        return new PeriodInfo(clean.toUpperCase(Locale.ROOT), clean);
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String normalizeSid(String raw) {
        if (raw == null) return null;
        String cleaned = raw.trim().replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) return null;
        return cleaned.toUpperCase(Locale.ROOT);
    }

    private boolean isPiiHeader(String normHeader) {
        return normHeader.contains("email")
            || normHeader.contains("e-mail")
            || normHeader.contains("dien thoai")
            || normHeader.contains("phone")
            || normHeader.contains("ngay sinh")
            || normHeader.contains("dob")
            || normHeader.contains("date of birth")
            || normHeader.contains("birth");
    }

    private String classifyTimeToEmployment(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "BLANK";
        String norm = normalizeText(raw);
        if (norm.isEmpty()) return "BLANK";

        // Excluded category: "Trên 12 tháng"
        if (norm.contains("tren 12") || norm.contains("> 12") || norm.contains(">12") || norm.contains("hon 12")) {
            return "OVER_12M";
        }
        if (norm.contains("duoi 3") || norm.contains("< 3") || norm.contains("<3")) {
            return "UNDER_3M";
        }
        if (norm.contains("3-6") || norm.contains("3 - 6") || norm.contains("3 den 6") || norm.contains("tu 3")) {
            return "FROM_3_TO_6M";
        }
        if (norm.contains("6-12") || norm.contains("6 - 12") || norm.contains("6 den 12") || norm.contains("tu 6")) {
            return "FROM_6_TO_12M";
        }
        return "OTHER";
    }

    private boolean isCurrentlyEmployed(String employmentStatus) {
        if (employmentStatus == null || employmentStatus.trim().isEmpty()) return false;
        String norm = normalizeText(employmentStatus);
        return norm.equals("da co viec lam") || norm.contains("da co viec lam");
    }

    private boolean isCountedEmployedWithin12m(String employmentStatus, String timeCode) {
        return isCurrentlyEmployed(employmentStatus)
            && timeCode != null
            && !"OVER_12M".equals(timeCode)
            && !"BLANK".equals(timeCode);
    }

    private BigDecimal calcRate(int numerator, int denominator) {
        if (denominator <= 0) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return BigDecimal.valueOf(numerator)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(denominator), 2, RoundingMode.HALF_UP);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return null;
        String trimmed = s.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private LocalDateTime parseDateTimeString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String s = raw.trim().replaceAll("\\s+", " ");
        for (DateTimeFormatter fmt : PARSE_DT_FMTS) {
            try {
                return LocalDateTime.parse(s, fmt);
            } catch (Exception ignored) {}
        }
        for (DateTimeFormatter fmt : PARSE_DATE_FMTS) {
            try {
                return LocalDate.parse(s, fmt).atStartOfDay();
            } catch (Exception ignored) {}
        }
        return null;
    }

    private LocalDateTime getCellDateTime(Cell cell, DataFormatter formatter) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                java.util.Date d = cell.getDateCellValue();
                if (d != null) {
                    return d.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
                }
            }
        } catch (Exception ignored) {}
        return parseDateTimeString(getCellString(cell, formatter));
    }

    private String getCellString(Cell cell, DataFormatter formatter) {
        if (cell == null) return "";
        if (cell.getCellType() == CellType.FORMULA) {
            try {
                CellType cached = cell.getCachedFormulaResultType();
                if (cached == CellType.NUMERIC) {
                    double v = cell.getNumericCellValue();
                    if (v == Math.floor(v) && !Double.isInfinite(v)) {
                        return String.valueOf((long) v);
                    }
                    return String.valueOf(v);
                } else if (cached == CellType.STRING) {
                    return cell.getStringCellValue().trim();
                } else if (cached == CellType.BOOLEAN) {
                    return String.valueOf(cell.getBooleanCellValue());
                }
            } catch (Exception ignored) {}
        }
        return formatter.formatCellValue(cell).trim();
    }

    private Integer parseLikertScore(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String s = raw.trim();
        try {
            double d = Double.parseDouble(s);
            int val = (int) Math.round(d);
            if (val >= 1 && val <= 5 && Math.abs(d - val) < 0.001) {
                return val;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * GET /api/kpi/h408/template
     * Downloads the unified 3-column Excel template for H4.08 (for both short and long profiles).
     * Legacy 18-column alumni survey template is preserved behind legacy_long_form=true (or LONG_FORM=true).
     */
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
        @RequestParam(value = "long_form", defaultValue = "false") boolean longForm,
        @RequestParam(value = "legacy_long_form", defaultValue = "false") boolean legacyLongForm
    ) {
        try {
            byte[] data;
            if (LONG_FORM || legacyLongForm) {
                data = generateLegacyAlumniSurveyTemplate();
                data = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                        data,
                        KpiTemplateProfileHelper.PROFILE_LONG,
                        "H4.08",
                        TEMPLATE_FILENAME
                );
            } else {
                String profile = longForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
                byte[] canonicalBytes = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, TEMPLATE_FILENAME);
                data = canonicalBytes != null ? canonicalBytes : generateShortTemplateFallback();
                data = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                        data,
                        profile,
                        "H4.08",
                        TEMPLATE_FILENAME
                );
            }

            HttpHeaders respHeaders = new HttpHeaders();
            respHeaders.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            respHeaders.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            respHeaders.setContentLength(data.length);
            return ResponseEntity.ok().headers(respHeaders).body(data);
        } catch (Exception e) {
            log.error("Error generating H4.08 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortTemplateFallback() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("TongHop");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            sheet.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI H4.08 — TỶ LỆ SINH VIÊN CÓ VIỆC LÀM SAU 12 THÁNG TỐT NGHIỆP");

            Row hdr = sheet.createRow(3);
            hdr.createCell(0).setCellValue("Năm");
            hdr.createCell(1).setCellValue("Số SV có việc làm trong 12 tháng");
            hdr.createCell(2).setCellValue("Tổng SV khảo sát");
            sheet.setColumnWidth(0, 4500);
            sheet.setColumnWidth(1, 9000);
            sheet.setColumnWidth(2, 6500);

            sheet.createRow(4).createCell(0).setCellValue(String.valueOf(Year.now().getValue()));

            XSSFSheet guide = wb.createSheet("Huongdan");
            guide.setColumnWidth(0, 22000);
            guide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI H4.08 — TỶ LỆ SINH VIÊN CÓ VIỆC LÀM SAU 12 THÁNG TỐT NGHIỆP");
            guide.createRow(1).createCell(0).setCellValue("Nhập Năm (yyyy), Số SV có việc làm trong 12 tháng (số nguyên >= 0) và Tổng SV khảo sát (số nguyên > tử số) tại sheet TongHop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateLegacyAlumniSurveyTemplate() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("Khao sat cuu SV (H4.08)");

            CellStyle headerStyle = wb.createCellStyle();
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(true);

            String[] headers = {
                "Timestamp",
                "Số cước công dân/ Mã sinh viên",
                "Giới tính:",
                "Trình độ đào tạo:",
                "Ngành học:",
                "Năm tốt nghiệp:",
                "Hình thức đào tạo:",
                "Cơ sở đào tạo:",
                "Tình hình việc làm hiện nay",
                "Thời gian tìm được việc làm sau tốt nghiệp",
                "Nguồn giúp Anh/Chị có việc làm hiện nay",
                "Mức thu nhập trung bình tháng hiện nay",
                "Loại hình cơ quan đang làm việc",
                "Mức độ phù hợp giữa công việc và ngành đào tạo",
                "Kiến thức, kỹ năng có được đào tạo có ích cho công việc hiện nay không?",
                "Những điểm Anh/Chị hài lòng nhất",
                "Những điểm Học viện cần cải thiện",
                "Gợi ý, kiến nghị khác"
            };

            Row hdr = sheet.createRow(0);
            hdr.setHeightInPoints(32);
            for (int i = 0; i < headers.length; i++) {
                Cell c = hdr.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(headerStyle);
                sheet.setColumnWidth(i, 5800);
            }

            Row sample = sheet.createRow(1);
            String[] sampleVals = {
                "2025-10-24 08:30:00", "B21DCQT122", "Nam", "Đại học", "Quản trị kinh doanh",
                "2025", "Chính quy", "Cơ sở đào tạo Tp. Hà Nội", "Đã có việc làm",
                "Dưới 3 tháng", "Trung tâm việc làm", "6-10 triệu", "Doanh nghiệp tư nhân",
                "Đúng ngành", "Có ích", "Giảng viên nhiệt tình", "Cơ sở vật chất", ""
            };
            for (int i = 0; i < sampleVals.length; i++) {
                sample.createCell(i).setCellValue(sampleVals[i]);
            }

            XSSFSheet info = wb.createSheet("Huong dan");
            info.setColumnWidth(0, 24000);
            String[] notes = {
                "HƯỚNG DẪN TẢI LÊN DỮ LIỆU KHẢO SÁT CỰU SINH VIÊN (KPI H4.08)",
                "1. Hệ thống hỗ trợ tải lên trực tiếp file xuất từ Google Forms / S-Link (.xlsx, .xls, .csv).",
                "2. Để đảm bảo quyền riêng tư, các cột Email, Số điện thoại, Ngày sinh (nếu có trong file) sẽ TỰ ĐỘNG BỊ BỎ QUA và không lưu vào CSDL.",
                "3. Cột 'Số cước công dân/ Mã sinh viên' (SID) được giữ lại để theo dõi và khử trùng lặp: nếu cùng 1 SID nộp nhiều lần, hệ thống chỉ tính bản ghi mới nhất theo Timestamp.",
                "4. Cách tính H4.08: Tử số = số phản hồi hợp lệ có 'Tình hình việc làm hiện nay' = 'Đã có việc làm' VÀ cột 'Thời gian tìm được việc làm sau tốt nghiệp' KHÁC 'Trên 12 tháng' và KHÔNG BỎ TRỐNG; Mẫu số = tổng số SV phản hồi duy nhất."
            };
            for (int i = 0; i < notes.length; i++) {
                info.createRow(i).createCell(0).setCellValue(notes[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    /**
     * GET /api/kpi/h408/analytics
     * Aggregated analytics for H4.08 detail view in /qa-dashboard/category:
     *  1. Ratio by major (Ngành học) over unique latest responders
     *  2. Time-to-employment distribution (among "Đã có việc làm")
     *  3. Monthly income distribution (among "Đã có việc làm")
     */
    @GetMapping("/analytics")
    public ResponseEntity<String> getAnalytics(
        @RequestParam(value = "period", required = false) String period
    ) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo requested = normalizePeriod(period, null);
            String targetPeriod = requested.periodCode;
            String targetLabel = requested.label;

            // Check if requested period exists; if not, fall back to latest available period in summary
            List<Map<String, Object>> summaryList = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, total_responders, employed_within_12m_count, " +
                "over_12m_count, blank_time_count, under_3m_count, from_3_to_6m_count, from_6_to_12m_count, " +
                "other_time_count, employment_rate, duplicate_ignored_count, source_mode, file_name " +
                "FROM dbo.kpi_h408_employment_summary WHERE period_code = ? ORDER BY id DESC",
                targetPeriod
            );

            if (summaryList.isEmpty()) {
                summaryList = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_responders, employed_within_12m_count, " +
                    "over_12m_count, blank_time_count, under_3m_count, from_3_to_6m_count, from_6_to_12m_count, " +
                    "other_time_count, employment_rate, duplicate_ignored_count, source_mode, file_name " +
                    "FROM dbo.kpi_h408_employment_summary ORDER BY report_period_label DESC, id DESC"
                );
            }

            if (summaryList.isEmpty()) {
                res.put("status", "SUCCESS");
                res.put("has_data", false);
                res.put("by_major", new JSONArray());
                res.put("by_time_to_employment", new JSONArray());
                res.put("by_monthly_income", new JSONArray());
                return ResponseEntity.ok(res.toString());
            }

            Map<String, Object> sumRow = summaryList.get(0);
            targetPeriod = String.valueOf(sumRow.get("period_code"));
            targetLabel = String.valueOf(sumRow.get("report_period_label"));

            int totalResp = sumRow.get("total_responders") instanceof Number ? ((Number) sumRow.get("total_responders")).intValue() : 0;
            int empWithin12m = sumRow.get("employed_within_12m_count") instanceof Number ? ((Number) sumRow.get("employed_within_12m_count")).intValue() : 0;
            int over12m = sumRow.get("over_12m_count") instanceof Number ? ((Number) sumRow.get("over_12m_count")).intValue() : 0;
            int blankCnt = sumRow.get("blank_time_count") instanceof Number ? ((Number) sumRow.get("blank_time_count")).intValue() : 0;
            int notEmployedCnt = Math.max(0, totalResp - (empWithin12m + over12m + blankCnt));

            JSONObject summaryObj = new JSONObject();
            summaryObj.put("period_code", targetPeriod);
            summaryObj.put("report_period_label", targetLabel);
            summaryObj.put("total_responders", totalResp);
            summaryObj.put("employed_within_12m_count", empWithin12m);
            summaryObj.put("over_12m_count", over12m);
            summaryObj.put("blank_time_count", blankCnt);
            summaryObj.put("not_employed_count", notEmployedCnt);
            summaryObj.put("employment_rate", sumRow.get("employment_rate"));
            summaryObj.put("duplicate_ignored_count", sumRow.get("duplicate_ignored_count"));

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT major, employment_status, time_to_employment_code, monthly_income " +
                "FROM dbo.alumni_responses " +
                "WHERE period_code = ? AND is_latest_by_sid = 1",
                targetPeriod
            );

            // 1. Group by major
            Map<String, int[]> majorStats = new LinkedHashMap<>(); // [total, employedWithin12m]
            // 2. Time to employment (employed only)
            Map<String, Integer> timeCounts = new LinkedHashMap<>();
            timeCounts.put("UNDER_3M", 0);
            timeCounts.put("FROM_3_TO_6M", 0);
            timeCounts.put("FROM_6_TO_12M", 0);
            timeCounts.put("OVER_12M", 0);
            // 3. Monthly income (employed only, ordered)
            Map<String, Integer> incomeCounts = new LinkedHashMap<>();
            incomeCounts.put("Dưới 6 triệu", 0);
            incomeCounts.put("6-10 triệu", 0);
            incomeCounts.put("10-15 triệu", 0);
            incomeCounts.put("15-20 triệu", 0);
            incomeCounts.put("Trên 20 triệu", 0);

            int employedTotal = 0;
            int employedWithIncome = 0;

            for (Map<String, Object> r : rows) {
                String major = r.get("major") != null ? String.valueOf(r.get("major")).trim() : "";
                if (major.isEmpty()) major = "Chưa xác định";
                String empStatus = r.get("employment_status") != null ? String.valueOf(r.get("employment_status")) : "";
                String timeCode = r.get("time_to_employment_code") != null ? String.valueOf(r.get("time_to_employment_code")) : "BLANK";
                String incomeRaw = r.get("monthly_income") != null ? String.valueOf(r.get("monthly_income")).trim() : "";

                boolean employed = isCurrentlyEmployed(empStatus);
                boolean counted12m = employed && isCountedEmployedWithin12m(empStatus, timeCode);

                int[] stat = majorStats.computeIfAbsent(major, k -> new int[2]);
                stat[0]++;
                if (counted12m) stat[1]++;

                if (employed) {
                    employedTotal++;
                    if (timeCounts.containsKey(timeCode)) {
                        timeCounts.put(timeCode, timeCounts.get(timeCode) + 1);
                    }
                    String incomeBracket = normalizeIncomeBracket(incomeRaw);
                    if (incomeBracket != null) {
                        incomeCounts.put(incomeBracket, incomeCounts.getOrDefault(incomeBracket, 0) + 1);
                        employedWithIncome++;
                    }
                }
            }

            // Build sorted by_major array (descending by rate, then by total)
            List<Map.Entry<String, int[]>> majorEntries = new ArrayList<>(majorStats.entrySet());
            majorEntries.sort((a, b) -> {
                double rateA = a.getValue()[0] > 0 ? (a.getValue()[1] * 100.0 / a.getValue()[0]) : 0.0;
                double rateB = b.getValue()[0] > 0 ? (b.getValue()[1] * 100.0 / b.getValue()[0]) : 0.0;
                int cmp = Double.compare(rateB, rateA);
                return cmp != 0 ? cmp : Integer.compare(b.getValue()[0], a.getValue()[0]);
            });

            JSONArray byMajorArr = new JSONArray();
            for (Map.Entry<String, int[]> e : majorEntries) {
                int tot = e.getValue()[0];
                int emp = e.getValue()[1];
                JSONObject obj = new JSONObject();
                obj.put("major", e.getKey());
                obj.put("short_label", shortenMajorLabel(e.getKey()));
                obj.put("total", tot);
                obj.put("employed_within_12m", emp);
                obj.put("rate", calcRate(emp, tot));
                byMajorArr.put(obj);
            }

            // Build by_time_to_employment array
            Map<String, String> timeLabels = Map.of(
                "UNDER_3M", "Dưới 3 tháng",
                "FROM_3_TO_6M", "3–6 tháng",
                "FROM_6_TO_12M", "6–12 tháng",
                "OVER_12M", "Trên 12 tháng"
            );
            JSONArray byTimeArr = new JSONArray();
            for (Map.Entry<String, Integer> e : timeCounts.entrySet()) {
                JSONObject obj = new JSONObject();
                obj.put("code", e.getKey());
                obj.put("label", timeLabels.getOrDefault(e.getKey(), e.getKey()));
                obj.put("count", e.getValue());
                obj.put("percentage", calcRate(e.getValue(), employedTotal));
                byTimeArr.put(obj);
            }

            // Build by_monthly_income array
            JSONArray byIncomeArr = new JSONArray();
            for (Map.Entry<String, Integer> e : incomeCounts.entrySet()) {
                JSONObject obj = new JSONObject();
                obj.put("bracket", e.getKey());
                obj.put("count", e.getValue());
                obj.put("percentage", calcRate(e.getValue(), employedWithIncome));
                byIncomeArr.put(obj);
            }

            res.put("status", "SUCCESS");
            res.put("has_data", !rows.isEmpty());
            res.put("summary", summaryObj);
            res.put("employed_total", employedTotal);
            res.put("by_major", byMajorArr);
            res.put("by_time_to_employment", byTimeArr);
            res.put("by_monthly_income", byIncomeArr);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error computing H4.08 analytics", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải biểu đồ phân tích H4.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    private String shortenMajorLabel(String major) {
        if (major == null) return "";
        String norm = normalizeText(major);
        if (norm.contains("cong nghe thong tin") && norm.contains("he thong thong tin")) {
            return "CNTT / HTTT / KHMT";
        }
        if (norm.contains("truyen thong da phuong tien")) {
            return "Truyền thông ĐPT";
        }
        if (norm.contains("cong nghe da phuong tien")) {
            return "Công nghệ ĐPT";
        }
        if (norm.contains("thuong mai dien tu")) {
            return "Thương mại điện tử";
        }
        if (norm.contains("quan tri kinh doanh")) {
            return "Quản trị kinh doanh";
        }
        if (norm.contains("dien tu vien thong")) {
            return "Điện tử Viễn thông";
        }
        return major.length() > 26 ? major.substring(0, 24) + "…" : major;
    }

    private String normalizeIncomeBracket(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String norm = normalizeText(raw);
        if (norm.contains("duoi 6") || norm.contains("< 6")) return "Dưới 6 triệu";
        if (norm.contains("6-10") || norm.contains("6 - 10")) return "6-10 triệu";
        if (norm.contains("10-15") || norm.contains("10 - 15")) return "10-15 triệu";
        if (norm.contains("15-20") || norm.contains("15 - 20")) return "15-20 triệu";
        if (norm.contains("tren 20") || norm.contains("> 20")) return "Trên 20 triệu";
        return null;
    }

    /**
     * GET /api/kpi/h408/data
     * Fetch stored H4.08 summary rows and sanitized alumni_responses for the active period.
     */
    @GetMapping("/data")
    public ResponseEntity<String> getData(
        @RequestParam(value = "period", required = false) String period,
        @RequestParam(value = "include_duplicates", required = false, defaultValue = "false") boolean includeDuplicates
    ) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo requested = normalizePeriod(period, null);
            JSONObject payload = buildDataPayload(requested.periodCode, includeDuplicates);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error loading H4.08 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải dữ liệu H4.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    /**
     * POST /api/kpi/h408/upload
     * Upload Excel (.xlsx/.xls) or CSV (.csv) alumni survey file.
     * Strips PII (Email, Phone, DoB), deduplicates by latest Timestamp per SID,
     * persists to dbo.alumni_responses and dbo.kpi_h408_employment_summary.
     */
    @PostMapping("/upload")
    @Transactional
    public ResponseEntity<String> uploadSurveyFile(
        @RequestParam("file") MultipartFile file,
        @RequestParam(value = "period", required = false) String period,
        @RequestParam(value = "user_id", required = false) Integer userId,
        @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
        @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
        @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
        @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
        @RequestParam(value = "batch_label", required = false) String batchLabel,
        @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
        @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
        @RequestParam(value = "duplicate_strategy", required = false, defaultValue = "SKIP_DUPLICATES") String duplicateStrategy,
        @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
        @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
        @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings
    ) {
        JSONObject res = new JSONObject();
        if (file == null || file.isEmpty()) {
            res.put("status", "ERROR");
            res.put("message", "Vui lòng chọn tệp Excel (.xlsx, .xls) hoặc CSV (.csv) hợp lệ.");
            return ResponseEntity.badRequest().body(res.toString());
        }

        try {
            Integer actorId = uploadedBy != null ? uploadedBy : userId;
            String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "alumni_survey.xlsx";
            String lowerName = fileName.toLowerCase(Locale.ROOT);
            PeriodInfo pInfo = normalizePeriod(period, null);
            String batchId = "ALUMNI_H408_" + System.currentTimeMillis();
            byte[] fileBytes = file.getBytes();

            if (!lowerName.endsWith(".csv")) {
                String profileError = KpiTemplateProfileHelper.validateUploadedTemplate(
                        fileBytes,
                        "H4.08",
                        KpiTemplateProfileHelper.PROFILE_LONG,
                        false
                );
                if (profileError != null) {
                    res.put("status", "ERROR");
                    res.put("message", profileError);
                    return ResponseEntity.badRequest().body(res.toString());
                }

                ShortSummaryParseResult shortResult = parseShortSummaryExcel(fileBytes, period);
                if (shortResult != null) {
                    if (shortResult.error != null) {
                        res.put("status", "ERROR");
                        res.put("message", shortResult.error);
                        return ResponseEntity.badRequest().body(res.toString());
                    }
                    BigDecimal employmentRate = calcRate(shortResult.employedWithin12m, shortResult.totalSurveyed);
                    if (batchLedgerService != null) {
                        return handleMultiBatchUploadH408(
                            shortResult.periodInfo, Collections.emptyList(),
                            shortResult.totalSurveyed, shortResult.employedWithin12m, employmentRate.doubleValue(),
                            fileBytes, fileName, actorId, uploadedByName,
                            KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                            batchLabel, sourceOrgId, sourceOrgName, duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                        );
                    }
                    String summaryNotes = String.format(
                        "H4.08 (%s): %d/%d SV có việc làm trong 12 tháng (%.2f%%).",
                        fileName, shortResult.employedWithin12m, shortResult.totalSurveyed, employmentRate.doubleValue()
                    );
                    jdbcTemplate.update("DELETE FROM dbo.alumni_responses WHERE period_code = ?", shortResult.periodInfo.periodCode);
                    jdbcTemplate.update("DELETE FROM dbo.kpi_h408_employment_summary WHERE period_code = ?", shortResult.periodInfo.periodCode);
                    jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_h408_employment_summary (" +
                        "period_code, report_period_label, total_raw_rows, duplicate_ignored_count, total_responders, " +
                        "employed_within_12m_count, over_12m_count, blank_time_count, " +
                        "under_3m_count, from_3_to_6m_count, from_6_to_12m_count, other_time_count, " +
                        "employment_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id" +
                        ") VALUES (?, ?, ?, 0, ?, ?, 0, 0, 0, 0, 0, 0, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, ?)",
                        shortResult.periodInfo.periodCode, shortResult.periodInfo.label,
                        shortResult.totalSurveyed, shortResult.totalSurveyed, shortResult.employedWithin12m,
                        employmentRate, truncate(summaryNotes, 1000), truncate(fileName, 255), actorId, batchId
                    );
                    JSONObject payload = buildDataPayload(shortResult.periodInfo.periodCode, false);
                    payload.put("status", "SUCCESS");
                    payload.put("active_value", employmentRate.doubleValue());
                    payload.put("batch_id", batchId);
                    payload.put("file_name", fileName);
                    payload.put("message", String.format(
                        "Đã tải lên dữ liệu H4.08 kỳ %s: %d/%d SV = %.2f%%.",
                        shortResult.periodInfo.label, shortResult.employedWithin12m, shortResult.totalSurveyed, employmentRate.doubleValue()
                    ));
                    return ResponseEntity.ok(payload.toString());
                }
            }

            List<AlumniRow> parsedRows;
            if (lowerName.endsWith(".csv")) {
                parsedRows = parseCsv(new ByteArrayInputStream(fileBytes));
            } else {
                parsedRows = parseExcel(new ByteArrayInputStream(fileBytes));
            }

            if (parsedRows.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Không tìm thấy dòng dữ liệu khảo sát hợp lệ nào trong tệp.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            // Deduplicate by normalized SID: keep only the latest submission (by submittedAt, tie-break by rowOrder)
            int duplicateIgnoredCount = applySidDeduplication(parsedRows);

            // Compute H4.08 metrics over unique latest responders
            int totalRawRows = parsedRows.size();
            int totalResponders = 0;
            int employedWithin12mCount = 0;
            int notEmployedCount = 0;
            int over12mCount = 0;
            int blankTimeCount = 0;
            int under3mCount = 0;
            int from3To6mCount = 0;
            int from6To12mCount = 0;
            int otherTimeCount = 0;

            for (AlumniRow r : parsedRows) {
                if (!r.isLatestBySid) continue;
                totalResponders++;
                if (!isCurrentlyEmployed(r.employmentStatus)) {
                    notEmployedCount++;
                    continue;
                }
                String code = r.timeToEmploymentCode;
                switch (code) {
                    case "UNDER_3M" -> {
                        under3mCount++;
                        employedWithin12mCount++;
                    }
                    case "FROM_3_TO_6M" -> {
                        from3To6mCount++;
                        employedWithin12mCount++;
                    }
                    case "FROM_6_TO_12M" -> {
                        from6To12mCount++;
                        employedWithin12mCount++;
                    }
                    case "OTHER" -> {
                        otherTimeCount++;
                        employedWithin12mCount++;
                    }
                    case "OVER_12M" -> over12mCount++;
                    default -> blankTimeCount++; // BLANK excluded from numerator
                }
            }

            BigDecimal employmentRate = calcRate(employedWithin12mCount, totalResponders);
            if (batchLedgerService != null) {
                return handleMultiBatchUploadH408(
                    pInfo, parsedRows, totalResponders, employedWithin12mCount, employmentRate.doubleValue(),
                    fileBytes, fileName, actorId, uploadedByName,
                    KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    batchLabel, sourceOrgId, sourceOrgName, duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                );
            }
            String summaryNotes = String.format(
                "H4.08 (Khảo sát cựu SV - %s): %d/%d SV đã có việc làm trong 12 tháng (%.2f%%). " +
                "Đã có việc làm: Dưới 3t=%d, 3-6t=%d, 6-12t=%d, Trên 12t=%d, Trống=%d. " +
                "Chưa có việc/Học tiếp/Khác=%d. Bỏ qua %d bản ghi trùng SID.",
                fileName, employedWithin12mCount, totalResponders, employmentRate.doubleValue(),
                under3mCount, from3To6mCount, from6To12mCount, over12mCount, blankTimeCount,
                notEmployedCount, duplicateIgnoredCount
            );

            // Replace existing batch data for this period
            jdbcTemplate.update("DELETE FROM dbo.alumni_responses WHERE period_code = ?", pInfo.periodCode);
            jdbcTemplate.update("DELETE FROM dbo.kpi_h408_employment_summary WHERE period_code = ?", pInfo.periodCode);

            // Batch insert sanitized responses into shared dbo.alumni_responses
            batchInsertAlumniRows(pInfo, parsedRows, fileName, batchId, actorId);

            // Insert H4.08 summary row
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_h408_employment_summary (" +
                "period_code, report_period_label, total_raw_rows, duplicate_ignored_count, total_responders, " +
                "employed_within_12m_count, over_12m_count, blank_time_count, " +
                "under_3m_count, from_3_to_6m_count, from_6_to_12m_count, other_time_count, " +
                "employment_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, ?)",
                pInfo.periodCode, pInfo.label, totalRawRows, duplicateIgnoredCount, totalResponders,
                employedWithin12mCount, over12mCount, blankTimeCount,
                under3mCount, from3To6mCount, from6To12mCount, otherTimeCount,
                employmentRate, truncate(summaryNotes, 1000), truncate(fileName, 255), actorId, batchId
            );

            JSONObject payload = buildDataPayload(pInfo.periodCode, false);
            payload.put("status", "SUCCESS");
            payload.put("batch_id", batchId);
            payload.put("file_name", fileName);
            payload.put("message", String.format(
                "Đã tải lên %d dòng khảo sát (%d SV duy nhất, bỏ qua %d bản ghi trùng SID). Tỷ lệ H4.08: %d/%d = %.2f%%.",
                totalRawRows, totalResponders, duplicateIgnoredCount,
                employedWithin12mCount, totalResponders, employmentRate.doubleValue()
            ));
            return ResponseEntity.ok(payload.toString());

        } catch (Exception e) {
            log.error("Error uploading H4.08 survey file", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xử lý tệp khảo sát H4.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    /**
     * DELETE /api/kpi/h408/data?period=...
     * Delete uploaded alumni_responses and H4.08 summary for a period.
     */
    @DeleteMapping("/data")
    @Transactional
    public ResponseEntity<String> deletePeriodData(
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pInfo = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches("H4.08", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededH408(pInfo.periodCode),
                    () -> jdbcTemplate.update("DELETE FROM dbo.kpi_h408_employment_summary WHERE period_code = ?", pInfo.periodCode),
                    () -> buildDataPayload(pInfo.periodCode, false));
            }
            int respDeleted = jdbcTemplate.update("DELETE FROM dbo.alumni_responses WHERE period_code = ?", pInfo.periodCode);
            int sumDeleted = jdbcTemplate.update("DELETE FROM dbo.kpi_h408_employment_summary WHERE period_code = ?", pInfo.periodCode);
            res.put("status", "SUCCESS");
            res.put("deleted_responses", respDeleted);
            res.put("deleted_summary", sumDeleted);
            res.put("message", "Đã xóa dữ liệu khảo sát cựu SV (H4.08) cho kỳ " + pInfo.label + ".");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting H4.08 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu H4.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    @Transactional
    public ResponseEntity<String> deleteSingleBatchH408(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pInfo = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("H4.08", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededH408(pInfo.periodCode),
            outcome -> recomputeH408FromActiveBatches(pInfo, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataPayload(pInfo.periodCode, false));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchH408(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pInfo = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("H4.08", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataPayload(pInfo.periodCode, false));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    @Transactional
    public ResponseEntity<String> restoreBatchH408(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pInfo = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("H4.08", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeH408FromActiveBatches(pInfo, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataPayload(pInfo.periodCode, false));
    }

    private void batchInsertAlumniRows(PeriodInfo pInfo, List<AlumniRow> rows, String fileName, String batchId, Integer actorId) {
        String insertRespSql =
            "INSERT INTO dbo.alumni_responses (" +
            "period_code, report_period_label, row_order, submitted_at, sid_raw, sid_normalized, is_latest_by_sid, " +
            "gender, education_level, major, graduation_year, training_mode, campus, " +
            "employment_status, time_to_employment, time_to_employment_code, job_source, monthly_income, " +
            "employer_type, job_relevance, knowledge_usefulness, knowledge_usefulness_2, " +
            "ratings_json, avg_satisfaction_score, most_satisfied_feedback, improvement_feedback, other_suggestions, " +
            "source_mode, slink_response_id, file_name, batch_id, uploaded_by" +
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'EXCEL_UPLOAD', NULL, ?, ?, ?)";
        jdbcTemplate.batchUpdate(insertRespSql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                AlumniRow r = rows.get(i);
                ps.setNString(1, pInfo.periodCode);
                ps.setNString(2, pInfo.label);
                ps.setInt(3, r.rowOrder);
                if (r.submittedAt != null) ps.setTimestamp(4, Timestamp.valueOf(r.submittedAt)); else ps.setNull(4, Types.TIMESTAMP);
                setNullableNString(ps, 5, r.sidRaw);
                setNullableNString(ps, 6, r.sidNormalized);
                ps.setBoolean(7, r.isLatestBySid);
                setNullableNString(ps, 8, r.gender);
                setNullableNString(ps, 9, r.educationLevel);
                setNullableNString(ps, 10, r.major);
                setNullableNString(ps, 11, r.graduationYear);
                setNullableNString(ps, 12, r.trainingMode);
                setNullableNString(ps, 13, r.campus);
                setNullableNString(ps, 14, r.employmentStatus);
                setNullableNString(ps, 15, r.timeToEmployment);
                ps.setNString(16, r.timeToEmploymentCode);
                setNullableNString(ps, 17, r.jobSource);
                setNullableNString(ps, 18, r.monthlyIncome);
                setNullableNString(ps, 19, r.employerType);
                setNullableNString(ps, 20, r.jobRelevance);
                setNullableNString(ps, 21, r.knowledgeUsefulness);
                setNullableNString(ps, 22, r.knowledgeUsefulness2);
                setNullableNString(ps, 23, r.ratingsJson);
                if (r.avgSatisfactionScore != null) ps.setBigDecimal(24, r.avgSatisfactionScore); else ps.setNull(24, Types.DECIMAL);
                setNullableNString(ps, 25, r.mostSatisfiedFeedback);
                setNullableNString(ps, 26, r.improvementFeedback);
                setNullableNString(ps, 27, r.otherSuggestions);
                setNullableNString(ps, 28, truncate(fileName, 255));
                ps.setNString(29, batchId);
                if (actorId != null) ps.setInt(30, actorId); else ps.setNull(30, Types.INTEGER);
            }
            @Override
            public int getBatchSize() { return rows.size(); }
        });
    }

    private Map<String, Set<String>> loadExistingSidKeysByBatchH408(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, sid_normalized FROM dbo.alumni_responses WHERE period_code = ? AND sid_normalized IS NOT NULL AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String sid = Objects.toString(r.get("sid_normalized"), "");
                if (!bId.isEmpty() && !sid.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(sid);
            }
        } catch (Exception e) { log.debug("loadExistingSidKeysByBatchH408 notice: {}", e.getMessage()); }
        return map;
    }

    private void ensureLegacySeededH408(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, total_responders, employed_within_12m_count, employment_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_h408_employment_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int emp = r.get("employed_within_12m_count") instanceof Number ? ((Number) r.get("employed_within_12m_count")).intValue() : 0;
            int tot = r.get("total_responders") instanceof Number ? ((Number) r.get("total_responders")).intValue() : 0;
            double rate = r.get("employment_rate") instanceof Number ? ((Number) r.get("employment_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("H4.08", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_H408_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) emp, (double) tot, rate, Math.max(tot, 1),
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededH408 notice: {}", e.getMessage()); }
    }

    private ResponseEntity<String> handleMultiBatchUploadH408(
            PeriodInfo pInfo, List<AlumniRow> parsedRows, int totalResponders, int employedWithin12mCount, double empRate,
            byte[] fileBytes, String fileName, Integer actorId, String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId, String batchLabel,
            String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean sharedDenominator, boolean dryRun, boolean confirmWarnings) {
        if (!dryRun && batchLedgerService.isPeriodApproved("H4.08", pInfo.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("H4.08", pInfo.periodCode);
        }
        ensureLegacySeededH408(pInfo.periodCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("H4.08", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        if (!parsedRows.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (AlumniRow r : parsedRows) {
                if (r.isLatestBySid && r.sidNormalized != null && !r.sidNormalized.isEmpty()) {
                    incomingKeys.put(r.sidNormalized, r.sidRaw != null ? r.sidRaw : r.sidNormalized);
                }
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingSidKeysByBatchH408(pInfo.periodCode, activeBatches), activeBatches, excludeId);
        }

        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        List<AlumniRow> effectiveRows = parsedRows;
        int effEmp = employedWithin12mCount, effTotal = totalResponders;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<AlumniRow> filtered = new ArrayList<>();
            int emp = 0, tot = 0;
            for (AlumniRow r : parsedRows) {
                if (r.sidNormalized != null && overlap.duplicateKeys.contains(r.sidNormalized)) continue;
                filtered.add(r);
                if (r.isLatestBySid) {
                    tot++;
                    if (isCountedEmployedWithin12m(r.employmentStatus, r.timeToEmploymentCode)) emp++;
                }
            }
            effectiveRows = filtered; effEmp = emp; effTotal = tot;
        }
        double effRate = calcRate(effEmp, effTotal).doubleValue();

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "H4.08"; incoming.periodCode = pInfo.periodCode; incoming.reportPeriodLabel = pInfo.label;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effEmp; incoming.denominator = (double) effTotal;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = effRate; incoming.rowCount = Math.max(effectiveRows.size(), 1);
        incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName; incoming.fileName = fileName;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.uploadedBy = actorId; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "phiếu khảo sát cựu SV (trùng SID)");
        }
        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse("H4.08", pInfo.periodCode, pInfo.label, "%", batchLedgerService.isPeriodApproved("H4.08", pInfo.periodCode), preview);
        }
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pInfo.periodCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pInfo.periodCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveRows.isEmpty()) {
            batchInsertAlumniRows(pInfo, effectiveRows, fileName, committedBatchId, actorId);
        }
        recomputeH408FromActiveBatches(pInfo, committed.activeBatches, committed.aggregate, actorId);

        JSONObject payload = buildDataPayload(pInfo.periodCode, false);
        payload.put("status", "SUCCESS").put("operation_id", committed.operationId)
            .put("upload_mode", committed.uploadMode.name()).put("active_batch_count", committed.activeBatches.size())
            .put("batch_id", committedBatchId).put("file_name", fileName)
            .put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho H4.08 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), payload.optDouble("active_value", effRate))
                : String.format("Đã tải lên dữ liệu khảo sát H4.08 thành công (%.2f%%).", effRate));
        return ResponseEntity.ok(payload.toString());
    }

    private void recomputeH408FromActiveBatches(PeriodInfo pInfo, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_h408_employment_summary WHERE period_code = ?", pInfo.periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) return;
        List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (activeIds.isEmpty()) return;
        Object[] args = new Object[activeIds.size() + 1];
        args[0] = pInfo.periodCode;
        for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT id, sid_normalized, submitted_at, row_order, is_latest_by_sid, employment_status, time_to_employment_code " +
            "FROM dbo.alumni_responses WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") ORDER BY id ASC", args);

        if (rows.isEmpty() && agg != null && agg.computedValue != null) {
            int empWithin12m = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
            int totalResp = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
            BigDecimal rate = BigDecimal.valueOf(agg.computedValue).setScale(2, RoundingMode.HALF_UP);
            KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
            String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
            String notes = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d SV có việc làm trong 12 tháng = %.2f%%).", activeBatches.size(), empWithin12m, totalResp, rate.doubleValue())
                : String.format("H4.08 (%s): %d/%d SV có việc làm trong 12 tháng (%.2f%%).", fileSummary, empWithin12m, totalResp, rate.doubleValue());
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_h408_employment_summary (" +
                "period_code, report_period_label, total_raw_rows, duplicate_ignored_count, total_responders, " +
                "employed_within_12m_count, over_12m_count, blank_time_count, " +
                "under_3m_count, from_3_to_6m_count, from_6_to_12m_count, other_time_count, " +
                "employment_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id" +
                ") VALUES (?, ?, ?, 0, ?, ?, 0, 0, 0, 0, 0, 0, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, ?)",
                pInfo.periodCode, pInfo.label, totalResp, totalResp,
                empWithin12m, rate, truncate(notes, 1000), truncate(fileSummary, 255), actorId, latest.batchId
            );
            return;
        }

        int totalRaw = rows.size();
        int totalResp = 0, empWithin12m = 0, over12m = 0, blankCnt = 0, under3m = 0, from3To6 = 0, from6To12 = 0, otherCnt = 0, notEmp = 0, dupIgnored = 0;
        Set<String> seenSids = new HashSet<>();
        for (Map<String, Object> r : rows) {
            boolean isLatest = Boolean.TRUE.equals(r.get("is_latest_by_sid")) || "1".equals(String.valueOf(r.get("is_latest_by_sid")));
            if (!isLatest) { dupIgnored++; continue; }
            String sid = r.get("sid_normalized") != null ? String.valueOf(r.get("sid_normalized")) : "";
            if (!sid.isEmpty() && !seenSids.add(sid)) { dupIgnored++; continue; }
            totalResp++;
            String empStatus = Objects.toString(r.get("employment_status"), "");
            if (!isCurrentlyEmployed(empStatus)) { notEmp++; continue; }
            String code = Objects.toString(r.get("time_to_employment_code"), "BLANK");
            switch (code) {
                case "UNDER_3M" -> { under3m++; empWithin12m++; }
                case "FROM_3_TO_6M" -> { from3To6++; empWithin12m++; }
                case "FROM_6_TO_12M" -> { from6To12++; empWithin12m++; }
                case "OTHER" -> { otherCnt++; empWithin12m++; }
                case "OVER_12M" -> over12m++;
                default -> blankCnt++;
            }
        }
        BigDecimal rate = calcRate(empWithin12m, totalResp);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String notes = String.format("H4.08 (%s): %d/%d SV có việc làm trong 12 tháng (%.2f%%). Chưa có việc/Khác=%d, bỏ qua %d trùng SID.",
            fileSummary, empWithin12m, totalResp, rate.doubleValue(), notEmp, dupIgnored);
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_h408_employment_summary (" +
            "period_code, report_period_label, total_raw_rows, duplicate_ignored_count, total_responders, " +
            "employed_within_12m_count, over_12m_count, blank_time_count, " +
            "under_3m_count, from_3_to_6m_count, from_6_to_12m_count, other_time_count, " +
            "employment_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id" +
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, ?)",
            pInfo.periodCode, pInfo.label, totalRaw, dupIgnored, totalResp,
            empWithin12m, over12m, blankCnt, under3m, from3To6, from6To12, otherCnt,
            rate, truncate(notes, 1000), truncate(fileSummary, 255), actorId, latest.batchId
        );
    }

    private void setNullableNString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val != null && !val.isEmpty()) {
            ps.setNString(index, val);
        } else {
            ps.setNull(index, Types.NVARCHAR);
        }
    }

    /**
     * Deduplicate parsed rows by sidNormalized:
     * For each duplicate SID group, keep only the row with the latest submittedAt
     * (if timestamps are equal or null, keep the row with the highest rowOrder).
     * Returns count of older duplicate rows marked isLatestBySid = false.
     */
    private int applySidDeduplication(List<AlumniRow> rows) {
        Map<String, AlumniRow> latestBySid = new HashMap<>();
        int ignoredCount = 0;

        for (AlumniRow r : rows) {
            if (r.sidNormalized == null || r.sidNormalized.isEmpty()) {
                r.isLatestBySid = true;
                continue;
            }
            AlumniRow existing = latestBySid.get(r.sidNormalized);
            if (existing == null) {
                r.isLatestBySid = true;
                latestBySid.put(r.sidNormalized, r);
            } else {
                boolean currentIsNewer = isNewerRow(r, existing);
                if (currentIsNewer) {
                    existing.isLatestBySid = false;
                    r.isLatestBySid = true;
                    latestBySid.put(r.sidNormalized, r);
                } else {
                    r.isLatestBySid = false;
                }
                ignoredCount++;
            }
        }
        return ignoredCount;
    }

    private boolean isNewerRow(AlumniRow candidate, AlumniRow existing) {
        if (candidate.submittedAt != null && existing.submittedAt != null) {
            int cmp = candidate.submittedAt.compareTo(existing.submittedAt);
            if (cmp != 0) return cmp > 0;
        } else if (candidate.submittedAt != null) {
            return true;
        } else if (existing.submittedAt != null) {
            return false;
        }
        return candidate.rowOrder > existing.rowOrder;
    }

    // =========================================================================
    // Header Mapping & Parsing (Short Summary + Legacy Excel/CSV)
    // =========================================================================

    private static class ShortSummaryParseResult {
        final PeriodInfo periodInfo;
        final int employedWithin12m;
        final int totalSurveyed;
        final String error;

        ShortSummaryParseResult(PeriodInfo periodInfo, int employedWithin12m, int totalSurveyed, String error) {
            this.periodInfo = periodInfo;
            this.employedWithin12m = employedWithin12m;
            this.totalSurveyed = totalSurveyed;
            this.error = error;
        }

        static ShortSummaryParseResult error(String message) {
            return new ShortSummaryParseResult(null, 0, 0, message);
        }
    }

    private Double parseStrictNumberCell(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA && evaluator != null) {
            try {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null || cv.getCellType() == CellType.BLANK || cv.getCellType() == CellType.ERROR) {
                    return null;
                }
                if (cv.getCellType() == CellType.NUMERIC) {
                    return cv.getNumberValue();
                }
                if (cv.getCellType() == CellType.STRING) {
                    String s = cv.getStringValue().trim().replace(",", "");
                    return s.isEmpty() ? null : Double.parseDouble(s);
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        if (type == CellType.NUMERIC) {
            return cell.getNumericCellValue();
        }
        if (type == CellType.STRING) {
            String s = cell.getStringCellValue().trim().replace(",", "");
            if (s.isEmpty()) return null;
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {
                return Double.NaN;
            }
        }
        if (type == CellType.BLANK) {
            return null;
        }
        return Double.NaN;
    }

    private String getEvaluatedCellString(Cell cell, DataFormatter formatter, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        if (cell.getCellType() == CellType.FORMULA && evaluator != null) {
            try {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return "";
                if (cv.getCellType() == CellType.NUMERIC) {
                    double v = cv.getNumberValue();
                    if (v == Math.floor(v) && !Double.isInfinite(v)) {
                        return String.valueOf((long) v);
                    }
                    return String.valueOf(v);
                }
                if (cv.getCellType() == CellType.STRING) {
                    return cv.getStringValue().trim();
                }
            } catch (Exception ignored) {}
        }
        return getCellString(cell, formatter);
    }

    /**
     * Detect and parse the unified 3-column H4.08 summary Excel format.
     * Returns null when the workbook is a legacy 18-column alumni survey Excel file.
     */
    private ShortSummaryParseResult parseShortSummaryExcel(byte[] fileBytes, String requestedPeriod) throws Exception {
        DataFormatter formatter = new DataFormatter();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(fileBytes))) {
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();

            Sheet sheet = null;
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                String sn = normalizeText(wb.getSheetName(s));
                if (sn.contains("tonghop") || sn.contains("tong hop") || sn.contains("summary")) {
                    sheet = wb.getSheetAt(s);
                    break;
                }
            }
            if (sheet == null) {
                for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                    String sn = normalizeText(wb.getSheetName(s));
                    if (!sn.contains("huong") && !sn.contains("guide")) {
                        sheet = wb.getSheetAt(s);
                        break;
                    }
                }
            }
            if (sheet == null) {
                return null;
            }

            int headerRowIdx = -1;
            int colYear = -1;
            int colEmployed = -1;
            int colTotal = -1;
            int maxScan = Math.min(10, sheet.getLastRowNum());

            for (int r = 0; r <= maxScan; r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                int lastCol = Math.max(row.getLastCellNum(), 0);
                boolean hasLegacyTimeCol = false;
                int foundYear = -1;
                int foundEmployed = -1;
                int foundTotal = -1;

                for (int c = 0; c < lastCol; c++) {
                    String h = normalizeText(getEvaluatedCellString(row.getCell(c), formatter, evaluator));
                    if (h.isEmpty()) continue;
                    if (h.contains("thoi gian") && h.contains("viec lam")) {
                        hasLegacyTimeCol = true;
                        break;
                    }
                    if (foundYear < 0 && (h.equals("nam") || h.startsWith("nam (") || h.contains("nam hoc")
                            || h.contains("ky bao cao") || h.contains("nam / ky") || h.contains("nam/ky"))) {
                        foundYear = c;
                    } else if (foundEmployed < 0 && !h.contains("thoi gian") && !h.contains("tinh hinh")
                            && (h.contains("co viec lam") || h.contains("viec lam trong 12") || h.contains("viec lam"))) {
                        foundEmployed = c;
                    } else if (foundTotal < 0 && (h.contains("tong sv khao sat") || h.contains("tong so sv") || h.contains("tong sv"))) {
                        foundTotal = c;
                    }
                }

                if (hasLegacyTimeCol) {
                    return null;
                }
                if (foundYear >= 0 && foundEmployed >= 0 && foundTotal >= 0) {
                    headerRowIdx = r;
                    colYear = foundYear;
                    colEmployed = foundEmployed;
                    colTotal = foundTotal;
                    break;
                }
            }

            if (headerRowIdx < 0) {
                return null;
            }

            Set<String> discoveredPeriods = new LinkedHashSet<>();
            PeriodInfo selectedPeriod = null;
            Integer selectedEmployed = null;
            Integer selectedTotal = null;

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                String firstCol = normalizeText(getEvaluatedCellString(row.getCell(0), formatter, evaluator));
                if (firstCol.startsWith("ghi chu") || firstCol.startsWith("luu y")
                        || firstCol.startsWith("huong dan") || firstCol.startsWith("tong")) {
                    break;
                }

                String yearRaw = getEvaluatedCellString(row.getCell(colYear), formatter, evaluator).trim();
                Double empVal = parseStrictNumberCell(row.getCell(colEmployed), evaluator);
                Double totVal = parseStrictNumberCell(row.getCell(colTotal), evaluator);

                if (empVal == null && totVal == null) {
                    continue;
                }

                if (!yearRaw.matches("^\\d{4}$")) {
                    return ShortSummaryParseResult.error("Dòng " + (r + 1) + ": Cột Năm phải đúng định dạng yyyy (4 chữ số, ví dụ: 2026).");
                }
                int yrInt = Integer.parseInt(yearRaw);
                if (yrInt < 2000 || yrInt > 2100) {
                    return ShortSummaryParseResult.error("Dòng " + (r + 1) + ": Cột Năm phải nằm trong khoảng 2000 đến 2100.");
                }

                if (empVal == null || Double.isNaN(empVal) || Double.isInfinite(empVal) || empVal < 0 || Math.floor(empVal) != empVal) {
                    return ShortSummaryParseResult.error("Dòng " + (r + 1) + ": Số SV có việc làm trong 12 tháng phải là số nguyên không âm.");
                }
                if (totVal == null || Double.isNaN(totVal) || Double.isInfinite(totVal) || totVal <= 0 || Math.floor(totVal) != totVal) {
                    return ShortSummaryParseResult.error("Dòng " + (r + 1) + ": Tổng SV khảo sát phải là số nguyên dương (> 0).");
                }

                int empInt = (int) Math.round(empVal);
                int totInt = (int) Math.round(totVal);
                if (totInt <= empInt) {
                    return ShortSummaryParseResult.error("Dòng " + (r + 1) + ": Tổng SV khảo sát (" + totInt
                            + ") phải lớn hơn Số SV có việc làm trong 12 tháng (" + empInt + ").");
                }

                String pCode = "ANNUAL_" + yearRaw;
                discoveredPeriods.add(pCode);
                selectedPeriod = new PeriodInfo(pCode, yearRaw);
                selectedEmployed = empInt;
                selectedTotal = totInt;
            }

            if (selectedPeriod == null || selectedEmployed == null || selectedTotal == null) {
                return ShortSummaryParseResult.error("Không tìm thấy dòng số liệu nào đã được điền trong tệp Excel.");
            }

            String cycleError = KpiPeriodValidationHelper.validateSingleCycle(requestedPeriod, discoveredPeriods);
            if (cycleError != null) {
                return ShortSummaryParseResult.error(cycleError);
            }

            return new ShortSummaryParseResult(selectedPeriod, selectedEmployed, selectedTotal, null);
        }
    }

    private static class ColumnMap {
        int timestampCol = -1;
        int sidCol = -1;
        int genderCol = -1;
        int educationLevelCol = -1;
        int majorCol = -1;
        int graduationYearCol = -1;
        int trainingModeCol = -1;
        int campusCol = -1;
        int employmentStatusCol = -1;
        int timeToEmploymentCol = -1;
        int jobSourceCol = -1;
        int monthlyIncomeCol = -1;
        int employerTypeCol = -1;
        int jobRelevanceCol = -1;
        int knowledgeUsefulnessCol = -1;
        int knowledgeUsefulness2Col = -1;
        int mostSatisfiedCol = -1;
        int improvementCol = -1;
        int otherSuggestionsCol = -1;
        final List<Integer> ratingCols = new ArrayList<>();
        final Map<Integer, String> headerNames = new LinkedHashMap<>();
    }

    private ColumnMap buildColumnMap(List<String> rawHeaders) {
        ColumnMap map = new ColumnMap();
        for (int i = 0; i < rawHeaders.size(); i++) {
            String raw = rawHeaders.get(i) != null ? rawHeaders.get(i).trim() : "";
            if (raw.isEmpty()) continue;
            String norm = normalizeText(raw);

            // Privacy guard: strictly skip Email, Phone, DoB columns
            if (isPiiHeader(norm)) {
                continue;
            }

            map.headerNames.put(i, raw);

            if (map.timestampCol == -1 && (norm.equals("timestamp") || norm.contains("dau thoi gian") || norm.contains("thoi gian nop"))) {
                map.timestampCol = i;
            } else if (map.sidCol == -1 && (norm.contains("ma sinh vien") || norm.contains("can cuoc") || norm.contains("cuoc cong dan") || norm.contains("cccd") || norm.equals("sid") || norm.equals("mssv"))) {
                map.sidCol = i;
            } else if (map.genderCol == -1 && norm.contains("gioi tinh")) {
                map.genderCol = i;
            } else if (map.educationLevelCol == -1 && norm.contains("trinh do dao tao")) {
                map.educationLevelCol = i;
            } else if (map.majorCol == -1 && (norm.contains("nganh hoc") || norm.equals("nganh"))) {
                map.majorCol = i;
            } else if (map.graduationYearCol == -1 && norm.contains("nam tot nghiep")) {
                map.graduationYearCol = i;
            } else if (map.trainingModeCol == -1 && norm.contains("hinh thuc dao tao")) {
                map.trainingModeCol = i;
            } else if (map.campusCol == -1 && norm.contains("co so dao tao")) {
                map.campusCol = i;
            } else if (map.employmentStatusCol == -1 && norm.contains("tinh hinh viec lam")) {
                map.employmentStatusCol = i;
            } else if (map.timeToEmploymentCol == -1 && norm.contains("thoi gian") && norm.contains("viec lam")) {
                // Matches both "Thời gian tìm được việc làm..." and typo "Thời gian tím được việc làm..."
                map.timeToEmploymentCol = i;
            } else if (map.jobSourceCol == -1 && norm.contains("nguon giup") && norm.contains("viec lam")) {
                map.jobSourceCol = i;
            } else if (map.monthlyIncomeCol == -1 && norm.contains("thu nhap")) {
                map.monthlyIncomeCol = i;
            } else if (map.employerTypeCol == -1 && norm.contains("loai hinh co quan")) {
                map.employerTypeCol = i;
            } else if (map.jobRelevanceCol == -1 && norm.contains("muc do phu hop")) {
                map.jobRelevanceCol = i;
            } else if (norm.contains("kien thuc") && norm.contains("ky nang") && norm.contains("co ich")) {
                if (map.knowledgeUsefulnessCol == -1) {
                    map.knowledgeUsefulnessCol = i;
                } else if (map.knowledgeUsefulness2Col == -1) {
                    map.knowledgeUsefulness2Col = i;
                }
            } else if (map.mostSatisfiedCol == -1 && norm.contains("hai long nhat")) {
                map.mostSatisfiedCol = i;
            } else if (map.improvementCol == -1 && norm.contains("can cai thien")) {
                map.improvementCol = i;
            } else if (map.otherSuggestionsCol == -1 && (norm.contains("goi y") || norm.contains("kien nghi"))) {
                map.otherSuggestionsCol = i;
            } else {
                // Candidate Likert rating column (e.g., 16 satisfaction questions)
                map.ratingCols.add(i);
            }
        }
        return map;
    }

    private List<AlumniRow> parseExcel(InputStream is) throws Exception {
        List<AlumniRow> results = new ArrayList<>();
        DataFormatter formatter = new DataFormatter();

        try (Workbook wb = WorkbookFactory.create(is)) {
            Sheet sheet = wb.getSheetAt(0);
            if (sheet == null || sheet.getLastRowNum() < 1) {
                return results;
            }

            // Locate header row (first row containing "thoi gian" + "viec lam" or "ma sinh vien")
            int headerRowIdx = findHeaderRow(sheet, formatter);
            Row headerRow = sheet.getRow(headerRowIdx);
            if (headerRow == null) return results;

            int colCount = headerRow.getLastCellNum();
            List<String> rawHeaders = new ArrayList<>(colCount);
            for (int c = 0; c < colCount; c++) {
                rawHeaders.add(getCellString(headerRow.getCell(c), formatter));
            }
            ColumnMap colMap = buildColumnMap(rawHeaders);
            if (colMap.timeToEmploymentCol == -1) {
                throw new IllegalArgumentException(
                    "Không tìm thấy cột 'Thời gian tìm được việc làm sau tốt nghiệp' trong tệp Excel."
                );
            }

            int seq = 0;
            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                List<String> vals = new ArrayList<>(colCount);
                boolean anyNonEmpty = false;
                for (int c = 0; c < colCount; c++) {
                    String v = getCellString(row.getCell(c), formatter);
                    if (!v.isEmpty()) anyNonEmpty = true;
                    vals.add(v);
                }
                if (!anyNonEmpty) continue;

                LocalDateTime submittedAt = colMap.timestampCol >= 0
                    ? getCellDateTime(row.getCell(colMap.timestampCol), formatter)
                    : null;

                AlumniRow alumni = buildAlumniRow(++seq, vals, colMap, submittedAt);
                if (alumni != null) {
                    results.add(alumni);
                }
            }
        }
        return results;
    }

    private int findHeaderRow(Sheet sheet, DataFormatter formatter) {
        int maxScan = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            short lastCell = row.getLastCellNum();
            for (int c = 0; c < lastCell; c++) {
                String val = normalizeText(getCellString(row.getCell(c), formatter));
                if ((val.contains("thoi gian") && val.contains("viec lam")) || val.contains("ma sinh vien")) {
                    return r;
                }
            }
        }
        return 0;
    }

    private List<AlumniRow> parseCsv(InputStream is) throws Exception {
        List<AlumniRow> results = new ArrayList<>();
        String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        // Strip UTF-8 BOM if present
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }

        List<List<String>> rows = parseRfc4180Csv(content);
        if (rows.size() < 2) return results;

        ColumnMap colMap = buildColumnMap(rows.get(0));
        if (colMap.timeToEmploymentCol == -1) {
            throw new IllegalArgumentException(
                "Không tìm thấy cột 'Thời gian tìm được việc làm sau tốt nghiệp' trong tệp CSV."
            );
        }

        int seq = 0;
        for (int i = 1; i < rows.size(); i++) {
            List<String> vals = rows.get(i);
            boolean anyNonEmpty = false;
            for (String v : vals) {
                if (v != null && !v.trim().isEmpty()) {
                    anyNonEmpty = true;
                    break;
                }
            }
            if (!anyNonEmpty) continue;

            LocalDateTime submittedAt = (colMap.timestampCol >= 0 && colMap.timestampCol < vals.size())
                ? parseDateTimeString(vals.get(colMap.timestampCol))
                : null;

            AlumniRow alumni = buildAlumniRow(++seq, vals, colMap, submittedAt);
            if (alumni != null) {
                results.add(alumni);
            }
        }
        return results;
    }

    private List<List<String>> parseRfc4180Csv(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;

        int len = content.length();
        for (int i = 0; i < len; i++) {
            char ch = content.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    currentRow.add(field.toString().trim());
                    field.setLength(0);
                } else if (ch == '\r') {
                    if (i + 1 < len && content.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString().trim());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (ch == '\n') {
                    currentRow.add(field.toString().trim());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString().trim());
            rows.add(currentRow);
        }
        return rows;
    }

    private String safeGet(List<String> vals, int idx) {
        if (idx < 0 || idx >= vals.size()) return null;
        String v = vals.get(idx);
        if (v == null) return null;
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private AlumniRow buildAlumniRow(int rowOrder, List<String> vals, ColumnMap colMap, LocalDateTime submittedAt) {
        String sidRaw = truncate(safeGet(vals, colMap.sidCol), 100);
        String timeRaw = truncate(safeGet(vals, colMap.timeToEmploymentCol), 100);
        String statusRaw = truncate(safeGet(vals, colMap.employmentStatusCol), 100);

        // Skip completely empty trailing rows
        if (sidRaw == null && timeRaw == null && statusRaw == null && submittedAt == null) {
            return null;
        }

        AlumniRow r = new AlumniRow();
        r.rowOrder = rowOrder;
        r.submittedAt = submittedAt;
        r.sidRaw = sidRaw;
        r.sidNormalized = normalizeSid(sidRaw);
        r.gender = truncate(safeGet(vals, colMap.genderCol), 30);
        r.educationLevel = truncate(safeGet(vals, colMap.educationLevelCol), 100);
        r.major = truncate(safeGet(vals, colMap.majorCol), 255);
        r.graduationYear = truncate(safeGet(vals, colMap.graduationYearCol), 50);
        r.trainingMode = truncate(safeGet(vals, colMap.trainingModeCol), 100);
        r.campus = truncate(safeGet(vals, colMap.campusCol), 255);
        r.employmentStatus = statusRaw;
        r.timeToEmployment = timeRaw;
        r.timeToEmploymentCode = classifyTimeToEmployment(timeRaw);
        r.jobSource = truncate(safeGet(vals, colMap.jobSourceCol), 255);
        r.monthlyIncome = truncate(safeGet(vals, colMap.monthlyIncomeCol), 100);
        r.employerType = truncate(safeGet(vals, colMap.employerTypeCol), 255);
        r.jobRelevance = truncate(safeGet(vals, colMap.jobRelevanceCol), 100);
        r.knowledgeUsefulness = truncate(safeGet(vals, colMap.knowledgeUsefulnessCol), 100);
        r.knowledgeUsefulness2 = truncate(safeGet(vals, colMap.knowledgeUsefulness2Col), 100);
        r.mostSatisfiedFeedback = safeGet(vals, colMap.mostSatisfiedCol);
        r.improvementFeedback = safeGet(vals, colMap.improvementCol);
        r.otherSuggestions = safeGet(vals, colMap.otherSuggestionsCol);

        // Collect Likert 1-5 ratings into JSON and compute average
        JSONObject ratingsObj = new JSONObject();
        int ratingSum = 0;
        int ratingCount = 0;
        for (int colIdx : colMap.ratingCols) {
            String rawVal = safeGet(vals, colIdx);
            Integer score = parseLikertScore(rawVal);
            if (score != null) {
                String hdrName = colMap.headerNames.getOrDefault(colIdx, "Q" + colIdx);
                ratingsObj.put(hdrName, score);
                ratingSum += score;
                ratingCount++;
            }
        }
        if (ratingCount > 0) {
            r.ratingsJson = ratingsObj.toString();
            r.avgSatisfactionScore = BigDecimal.valueOf(ratingSum)
                    .divide(BigDecimal.valueOf(ratingCount), 2, RoundingMode.HALF_UP);
        }

        return r;
    }

    // =========================================================================
    // Response Payload Builder
    // =========================================================================

    private JSONObject buildDataPayload(String activePeriodCode, boolean includeDuplicates) {
        JSONObject payload = new JSONObject();

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, total_raw_rows, duplicate_ignored_count, total_responders, " +
            "employed_within_12m_count, over_12m_count, blank_time_count, " +
            "under_3m_count, from_3_to_6m_count, from_6_to_12m_count, other_time_count, " +
            "employment_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_h408_employment_summary ORDER BY report_period_label DESC, id DESC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRowObj = null;
        String resolvedPeriod = activePeriodCode;
        String resolvedLabel = activePeriodCode;

        for (Map<String, Object> r : summaryRows) {
            JSONObject obj = new JSONObject();
            String pCode = String.valueOf(r.get("period_code"));
            String pLabel = String.valueOf(r.get("report_period_label"));
            obj.put("id", r.get("id"));
            obj.put("period_code", pCode);
            obj.put("report_period_label", pLabel);
            obj.put("total_raw_rows", r.get("total_raw_rows"));
            obj.put("duplicate_ignored_count", r.get("duplicate_ignored_count"));
            int totalResp = r.get("total_responders") instanceof Number ? ((Number) r.get("total_responders")).intValue() : 0;
            int empWithin12m = r.get("employed_within_12m_count") instanceof Number ? ((Number) r.get("employed_within_12m_count")).intValue() : 0;
            int over12m = r.get("over_12m_count") instanceof Number ? ((Number) r.get("over_12m_count")).intValue() : 0;
            int blankCnt = r.get("blank_time_count") instanceof Number ? ((Number) r.get("blank_time_count")).intValue() : 0;
            int notEmployedCnt = Math.max(0, totalResp - (empWithin12m + over12m + blankCnt));

            obj.put("total_responders", totalResp);
            obj.put("employed_within_12m_count", empWithin12m);
            obj.put("not_employed_count", notEmployedCnt);
            obj.put("over_12m_count", over12m);
            obj.put("blank_time_count", blankCnt);
            obj.put("under_3m_count", r.get("under_3m_count"));
            obj.put("from_3_to_6m_count", r.get("from_3_to_6m_count"));
            obj.put("from_6_to_12m_count", r.get("from_6_to_12m_count"));
            obj.put("other_time_count", r.get("other_time_count"));
            obj.put("employment_rate", r.get("employment_rate"));
            obj.put("source_mode", r.get("source_mode"));
            obj.put("validation_status", r.get("validation_status"));
            obj.put("notes", r.get("notes") != null ? r.get("notes") : JSONObject.NULL);
            obj.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            obj.put("uploaded_at", r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : JSONObject.NULL);
            obj.put("batch_id", r.get("batch_id"));
            rowsArr.put(obj);

            if (activeRowObj == null && pCode.equalsIgnoreCase(activePeriodCode)) {
                activeRowObj = obj;
                resolvedPeriod = pCode;
                resolvedLabel = pLabel;
            }
        }

        List<String> activeBatchIds = Collections.emptyList();
        if (batchLedgerService != null && resolvedPeriod != null && !resolvedPeriod.isEmpty()) {
            ensureLegacySeededH408(resolvedPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(payload, "H4.08", resolvedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
            activeBatchIds = KpiBatchLedgerService.extractActiveBatchIds(
                batchLedgerService.listBatches("H4.08", resolvedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false)
            );
        }

        List<Map<String, Object>> respRows;
        if (batchLedgerService != null && !activeBatchIds.isEmpty()) {
            Object[] args = new Object[activeBatchIds.size() + 1];
            args[0] = resolvedPeriod;
            for (int i = 0; i < activeBatchIds.size(); i++) args[i + 1] = activeBatchIds.get(i);
            String respSql =
                "SELECT id, row_order, submitted_at, sid_raw, is_latest_by_sid, gender, education_level, major, " +
                "graduation_year, training_mode, campus, employment_status, time_to_employment, time_to_employment_code, " +
                "job_source, monthly_income, employer_type, job_relevance, avg_satisfaction_score, source_mode " +
                "FROM dbo.alumni_responses WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeBatchIds.size()) + ") " +
                (includeDuplicates ? "" : "AND is_latest_by_sid = 1 ") +
                "ORDER BY row_order ASC, id ASC";
            respRows = jdbcTemplate.queryForList(respSql, args);
        } else if (batchLedgerService != null && activeRowObj == null) {
            respRows = Collections.emptyList();
        } else {
            String respSql =
                "SELECT id, row_order, submitted_at, sid_raw, is_latest_by_sid, gender, education_level, major, " +
                "graduation_year, training_mode, campus, employment_status, time_to_employment, time_to_employment_code, " +
                "job_source, monthly_income, employer_type, job_relevance, avg_satisfaction_score, source_mode " +
                "FROM dbo.alumni_responses WHERE period_code = ? " +
                (includeDuplicates ? "" : "AND is_latest_by_sid = 1 ") +
                "ORDER BY row_order ASC, id ASC";
            respRows = jdbcTemplate.queryForList(respSql, resolvedPeriod);
        }
        JSONArray responsesArr = new JSONArray();
        for (Map<String, Object> d : respRows) {
            JSONObject obj = new JSONObject();
            obj.put("id", d.get("id"));
            obj.put("row_order", d.get("row_order"));
            Object ts = d.get("submitted_at");
            if (ts instanceof Timestamp) {
                obj.put("submitted_at", ((Timestamp) ts).toLocalDateTime().format(DISPLAY_DT_FMT));
            } else {
                obj.put("submitted_at", ts != null ? String.valueOf(ts) : "");
            }
            obj.put("sid", d.get("sid_raw") != null ? d.get("sid_raw") : "");
            boolean isLatest = Boolean.TRUE.equals(d.get("is_latest_by_sid")) || "1".equals(String.valueOf(d.get("is_latest_by_sid")));
            obj.put("is_latest_by_sid", isLatest);
            obj.put("gender", d.get("gender") != null ? d.get("gender") : "");
            obj.put("education_level", d.get("education_level") != null ? d.get("education_level") : "");
            obj.put("major", d.get("major") != null ? d.get("major") : "");
            obj.put("graduation_year", d.get("graduation_year") != null ? d.get("graduation_year") : "");
            obj.put("training_mode", d.get("training_mode") != null ? d.get("training_mode") : "");
            obj.put("campus", d.get("campus") != null ? d.get("campus") : "");
            String empStatus = d.get("employment_status") != null ? String.valueOf(d.get("employment_status")) : "";
            obj.put("employment_status", empStatus);
            obj.put("time_to_employment", d.get("time_to_employment") != null ? d.get("time_to_employment") : "");
            String timeCode = d.get("time_to_employment_code") != null ? String.valueOf(d.get("time_to_employment_code")) : "BLANK";
            obj.put("time_to_employment_code", timeCode);
            obj.put("counted_within_12m", isLatest && isCountedEmployedWithin12m(empStatus, timeCode));
            obj.put("job_source", d.get("job_source") != null ? d.get("job_source") : "");
            obj.put("monthly_income", d.get("monthly_income") != null ? d.get("monthly_income") : "");
            obj.put("employer_type", d.get("employer_type") != null ? d.get("employer_type") : "");
            obj.put("job_relevance", d.get("job_relevance") != null ? d.get("job_relevance") : "");
            obj.put("avg_satisfaction_score", d.get("avg_satisfaction_score") != null ? d.get("avg_satisfaction_score") : JSONObject.NULL);
            obj.put("source_mode", d.get("source_mode") != null ? d.get("source_mode") : "EXCEL_UPLOAD");
            responsesArr.put(obj);
        }

        payload.put("active_period", resolvedPeriod);
        payload.put("active_report_label", resolvedLabel);
        payload.put("active_value", activeRowObj != null ? activeRowObj.optDouble("employment_rate", 0.0) : JSONObject.NULL);
        payload.put("active_row", activeRowObj != null ? activeRowObj : JSONObject.NULL);
        payload.put("rows", rowsArr);
        payload.put("responses", responsesArr);
        return payload;
    }
}
