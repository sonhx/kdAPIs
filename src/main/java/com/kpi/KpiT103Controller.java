package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT103Controller - REST endpoints for KPI T1.03
 * "Tỷ lệ sinh viên tốt nghiệp đúng hạn"
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 *
 * Biểu mẫu Excel động (từ dbo.training_programs hệ Đại học, mã 7xxxxxx):
 *   - 2 sheet: HN (Cơ sở Hà Nội) và HCM (Cơ sở TP.HCM) + sheet Huongdan
 *   - Hàng = Ngành / Chương trình đào tạo; Cột = 4 chỉ tiêu số nguyên (Đầu khóa, Cuối khóa, Đủ ĐK, Tốt nghiệp)
 *   - Không yêu cầu cột tỷ lệ (%) hay công thức Excel — backend tự động tính toàn bộ tỷ lệ và tổng hợp.
 *   - Vẫn hỗ trợ fallback đọc biểu mẫu ngang cũ (legacy) để tương thích ngược.
 *
 * Hỗ trợ nhập 2 đợt xét tốt nghiệp trong cùng 1 năm học:
 *   - DOT_1: Đợt 1 (Tháng 5 – Khối Kỹ thuật)
 *   - DOT_2: Đợt 2 (Tháng 10 – Khối Kinh tế & Truyền thông + bổ sung Kỹ thuật)
 */
@RestController
@RequestMapping({"/api/kpi/t103", "/kpi/t103"})
public class KpiT103Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT103Controller.class);

    // Feature flag: set to true to re-enable the detailed multi-sheet/major-breakdown T1.03 long form by default
    public static final boolean DEFAULT_LONG_FORM = false;

    public static final String BATCH_DOT_1 = "DOT_1";
    public static final String BATCH_DOT_2 = "DOT_2";
    public static final String LABEL_DOT_1 = "Đợt 1 (Tháng 5 – Khối Kỹ thuật)";
    public static final String LABEL_DOT_2 = "Đợt 2 (Tháng 10 – Khối Kinh tế & TT + bổ sung Kỹ thuật)";
    public static final String SHORT_LABEL_DOT_1 = "Đợt 1";
    public static final String SHORT_LABEL_DOT_2 = "Đợt 2";
    public static final String GROUP_LABEL_TECH = "Khối Kỹ thuật";
    public static final String GROUP_LABEL_ECON = "Khối Kinh tế & TT";
    public static final String TEMPLATE_FILENAME = "mau_t103_tot_nghiep_dung_han.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t103_graduation_data and dbo.kpi_t103_major_breakdown are managed via migrations V28 & V91.
    }

    /**
     * Standardize period string to SCHOOLYEAR_YYYY-YYYY
     */
    static String normalizePeriod(String period) {
        if (period == null || period.trim().isEmpty()) {
            return "SCHOOLYEAR_2025-2026";
        }
        String clean = period.trim();
        if (clean.matches("(?i)SCHOOLYEAR_\\d{4}-\\d{4}")) {
            return clean.toUpperCase(Locale.ROOT);
        }
        Matcher m = Pattern.compile("(\\d{4})[-_](\\d{4})").matcher(clean);
        if (m.find()) {
            return "SCHOOLYEAR_" + m.group(1) + "-" + m.group(2);
        }
        return clean;
    }

    /**
     * Normalize batch_code to DOT_1 or DOT_2
     */
    static String normalizeBatchCode(String batchCode) {
        if (batchCode == null || batchCode.trim().isEmpty()) {
            return BATCH_DOT_1;
        }
        String clean = batchCode.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if (clean.equals("DOT_2") || clean.equals("DOT2") || clean.equals("2")
                || clean.equals("BATCH_2") || clean.equals("BATCH2")
                || clean.equals("FALL") || clean.equals("OCT") || clean.equals("OCTOBER") || clean.equals("T10")) {
            return BATCH_DOT_2;
        }
        return BATCH_DOT_1;
    }

    static String defaultBatchLabel(String batchCode) {
        return BATCH_DOT_2.equals(batchCode) ? LABEL_DOT_2 : LABEL_DOT_1;
    }

    static String defaultShortBatchLabel(String batchCode) {
        return BATCH_DOT_2.equals(batchCode) ? SHORT_LABEL_DOT_2 : SHORT_LABEL_DOT_1;
    }

    static String extractSchoolYear(String period) {
        if (period != null && !period.trim().isEmpty()) {
            Matcher m = Pattern.compile("(20\\d{2})\\s*[-–_]\\s*(20\\d{2})").matcher(period.trim());
            if (m.find()) {
                return m.group(1) + "-" + m.group(2);
            }
        }
        Calendar cal = Calendar.getInstance();
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        return month >= 9 ? (year + "-" + (year + 1)) : ((year - 1) + "-" + year);
    }

    static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    static String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Classify an undergraduate training program into KY_THUAT or KINH_TE based on MOET 7-digit code & name.
     * - KY_THUAT: 748xxxx (IT/CS/AI/Security), 751xxxx (Electrical/Semiconductor), 752xxxx (Telecom/IoT/Control),
     *             7329xxx (Multimedia Technology / Game)
     * - KINH_TE:  73201xx (Journalism / Multimedia Comm / PR), 734xxxx (Business / Marketing / E-com / Finance / Accounting)
     */
    static String classifyFacultyGroup(String code, String name) {
        String c = code != null ? code.trim() : "";
        if (c.startsWith("748") || c.startsWith("751") || c.startsWith("752") || c.startsWith("7329")) {
            return "KY_THUAT";
        }
        if (c.startsWith("732") || c.startsWith("734")) {
            return "KINH_TE";
        }
        String norm = normalizeText(name);
        if (norm.contains("kinh te") || norm.contains("quan tri") || norm.contains("marketing")
                || norm.contains("ke toan") || norm.contains("tai chinh") || norm.contains("fintech")
                || norm.contains("thuong mai") || norm.contains("bao chi") || norm.contains("quan he cong chung")
                || norm.contains("truyen thong da phuong tien") || norm.contains("logistics")) {
            return "KINH_TE";
        }
        return "KY_THUAT";
    }

    static String parseFacultyGroupLabel(String rawLabel, String fallbackCode, String fallbackName) {
        String norm = normalizeText(rawLabel);
        if (!norm.isEmpty()) {
            if (norm.contains("kinh te") || norm.contains("kinh_te") || norm.contains("truyen thong") || norm.equals("kt&tt")) {
                return "KINH_TE";
            }
            if (norm.contains("ky thuat") || norm.contains("ky_thuat") || norm.equals("kt")) {
                return "KY_THUAT";
            }
        }
        return classifyFacultyGroup(fallbackCode, fallbackName);
    }

    static String facultyGroupDisplayLabel(String facultyGroup) {
        return "KINH_TE".equalsIgnoreCase(facultyGroup) ? GROUP_LABEL_ECON : GROUP_LABEL_TECH;
    }

    /**
     * Load undergraduate training programs (code LIKE '7%', excluding postgraduate 8xxxxxx) from DB.
     */
    List<ProgramItem> loadUndergraduatePrograms() {
        List<ProgramItem> list = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT code, name FROM dbo.training_programs " +
                "WHERE code IS NOT NULL AND LTRIM(RTRIM(code)) LIKE '7%' " +
                "ORDER BY code, name"
            );
            for (Map<String, Object> r : rows) {
                String code = r.get("code") != null ? String.valueOf(r.get("code")).trim() : "";
                String name = r.get("name") != null ? String.valueOf(r.get("name")).trim() : "";
                if (code.isEmpty() && name.isEmpty()) continue;
                String group = classifyFacultyGroup(code, name);
                list.add(new ProgramItem(code, name, group));
            }
        } catch (Exception e) {
            log.warn("Could not load undergraduate programs from dbo.training_programs, using fallback list: {}", e.getMessage());
        }

        if (list.isEmpty()) {
            list = defaultUndergraduatePrograms();
        }

        // Order: Khối Kỹ thuật first (for Đợt 1 in May), then Khối Kinh tế & TT (for Đợt 2 in Oct), sorted by code & name
        list.sort((a, b) -> {
            int ga = "KY_THUAT".equals(a.facultyGroup) ? 0 : 1;
            int gb = "KY_THUAT".equals(b.facultyGroup) ? 0 : 1;
            if (ga != gb) return Integer.compare(ga, gb);
            int cmp = a.code.compareToIgnoreCase(b.code);
            return cmp != 0 ? cmp : a.name.compareToIgnoreCase(b.name);
        });
        return list;
    }

    static List<ProgramItem> defaultUndergraduatePrograms() {
        List<ProgramItem> list = new ArrayList<>();
        list.add(new ProgramItem("7329001", "Ngành Công nghệ đa phương tiện", "KY_THUAT"));
        list.add(new ProgramItem("7480107", "Ngành Trí tuệ nhân tạo", "KY_THUAT"));
        list.add(new ProgramItem("7480201", "Ngành Công nghệ thông tin", "KY_THUAT"));
        list.add(new ProgramItem("7480201", "Chương trình Công nghệ thông tin hệ CLC", "KY_THUAT"));
        list.add(new ProgramItem("7480202", "Ngành An toàn thông tin", "KY_THUAT"));
        list.add(new ProgramItem("7510301", "Ngành Công nghệ kỹ thuật Điện, Điện tử", "KY_THUAT"));
        list.add(new ProgramItem("7520207", "Ngành Kỹ thuật Điện tử viễn thông", "KY_THUAT"));
        list.add(new ProgramItem("7520208", "Ngành Công nghệ Internet vạn vật (IoT)", "KY_THUAT"));
        list.add(new ProgramItem("7520216", "Ngành Kỹ thuật Điều khiển và Tự động hóa", "KY_THUAT"));
        list.add(new ProgramItem("7320101", "Ngành Báo chí", "KINH_TE"));
        list.add(new ProgramItem("7320104", "Ngành Truyền thông đa phương tiện", "KINH_TE"));
        list.add(new ProgramItem("7340101", "Ngành Quản trị kinh doanh", "KINH_TE"));
        list.add(new ProgramItem("7340115", "Ngành Marketing", "KINH_TE"));
        list.add(new ProgramItem("7340122", "Ngành Thương mại điện tử", "KINH_TE"));
        list.add(new ProgramItem("7340205", "Ngành Công nghệ tài chính – Fintech", "KINH_TE"));
        list.add(new ProgramItem("7340301", "Ngành Kế toán", "KINH_TE"));
        return list;
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t103/template - Download Excel template
    //    - Short form (default, long_form=false): 1-sheet whole-institute template
    //    - Long form (long_form=true): dynamic HN & HCM undergraduate programs template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm,
            @RequestParam(value = "period", required = false) String period) {
        boolean useLongForm = DEFAULT_LONG_FORM || longForm;
        try {
            byte[] data;
            String profile = useLongForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            if (useLongForm) {
                List<ProgramItem> programs = loadUndergraduatePrograms();
                data = buildDynamicTemplateWorkbook(programs);
            } else {
                byte[] staticData = KpiTemplateProfileHelper.loadCanonicalTemplate(
                        TEMPLATE_FILENAME, KpiTemplateProfileHelper.PROFILE_SHORT, TEMPLATE_FILENAME);
                if (staticData == null) {
                    staticData = loadStaticShortTemplate(TEMPLATE_FILENAME);
                }
                if (staticData != null) {
                    data = staticData;
                } else {
                    String schoolYear = extractSchoolYear(period);
                    data = buildShortTemplateWorkbook(schoolYear);
                }
            }
            data = KpiTemplateProfileHelper.stampKeywordsIfMissing(data, profile, "T1.03", TEMPLATE_FILENAME);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error generating T1.03 template (long_form={})", useLongForm, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private static byte[] loadStaticShortTemplate(String filename) {
        String[] possiblePaths = {
            "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + filename,
            "public/templates/" + filename
        };
        for (String p : possiblePaths) {
            File f = new File(p);
            if (f.exists() && f.canRead()) {
                try {
                    return Files.readAllBytes(Paths.get(p));
                } catch (Exception e) {
                    log.warn("Could not read static template {}: {}", p, e.getMessage());
                }
            }
        }
        return null;
    }

    /**
     * Minimal Apache POI fallback for the short-form whole-institute workbook
     * (used only if the ExcelJS-generated static template is not found on disk).
     */
    static byte[] buildShortTemplateWorkbook(String schoolYear) throws Exception {
        String effectiveSchoolYear = (schoolYear != null && !schoolYear.trim().isEmpty()) ? schoolYear.trim() : "2025-2026";
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            XSSFSheet sheet = wb.createSheet("TongHop");
            sheet.setColumnWidth(0, 1800);
            sheet.setColumnWidth(1, 5200);
            sheet.setColumnWidth(2, 8200);
            sheet.setColumnWidth(3, 6600);

            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0)
                .setCellValue("BIỂU MẪU NHẬP LIỆU KPI T1.03 — TỶ LỆ SINH VIÊN TỐT NGHIỆP ĐÚNG HẠN");

            Row headerRow = sheet.createRow(3);
            String[] headers = {
                "STT",
                "Năm học",
                "SV tốt nghiệp đúng thời hạn",
                "Tổng SV khóa học"
            };
            for (int col = 0; col < headers.length; col++) {
                headerRow.createCell(col).setCellValue(headers[col]);
            }

            Row dataRow = sheet.createRow(4);
            dataRow.createCell(0).setCellValue(1);
            dataRow.createCell(1).setCellValue(effectiveSchoolYear);

            buildShortGuideSheet(wb);

            wb.setActiveSheet(0);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static void buildShortGuideSheet(XSSFWorkbook wb) {
        XSSFSheet ws = wb.createSheet("Huongdan");
        ws.setColumnWidth(0, 28000);

        String[] lines = {
            "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU RÚT GỌN KPI T1.03 — TỶ LỆ SINH VIÊN TỐT NGHIỆP ĐÚNG HẠN",
            "1. Nhập số liệu tổng hợp toàn Học viện tại sheet \"TongHop\" cho 1 năm học khớp kỳ đang chọn.",
            "2. Cột C — SV tốt nghiệp đúng thời hạn: số nguyên >= 0.",
            "3. Cột D — Tổng SV khóa học: số nguyên >= 0 (Đợt 1 phải > 0; Đợt 2 bổ sung có thể nhập 0).",
            "4. Tỷ lệ (%) được hệ thống tự động tính khi tải lên tệp Excel.",
            "5. Hỗ trợ 2 đợt nhập liệu (Đợt 1 & Đợt 2). Khi cả 2 đợt đều có dữ liệu, hệ thống tự cộng dồn để tính tỷ lệ T1.03 toàn năm học."
        };

        for (int i = 0; i < lines.length; i++) {
            ws.createRow(i).createCell(0).setCellValue(lines[i]);
        }
    }

    /**
     * Build the transposed vertical workbook with 2 data sheets (HN, HCM) + Huongdan.
     * Numbers only — no percentage columns and no required Excel formulas.
     */
    static byte[] buildDynamicTemplateWorkbook(List<ProgramItem> programs) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            TemplateStyles styles = new TemplateStyles(wb);

            buildCampusSheet(wb, "HN", "CƠ SỞ HÀ NỘI (BVH)", programs, styles);
            buildCampusSheet(wb, "HCM", "CƠ SỞ TP. HỒ CHÍ MINH (BVS)", programs, styles);
            buildGuideSheet(wb, styles);

            wb.write(out);
            return out.toByteArray();
        }
    }

    private static ProgramItem selectSampleProgram(List<ProgramItem> programs) {
        if (programs != null && !programs.isEmpty()) {
            for (ProgramItem p : programs) {
                if ("7480201".equals(p.code) && p.name != null
                        && p.name.trim().equalsIgnoreCase("Ngành Công nghệ thông tin")) {
                    return p;
                }
            }
            return programs.get(0);
        }
        return new ProgramItem("7480201", "Ngành Công nghệ thông tin", "KY_THUAT");
    }

    private static float estimateGuideRowHeight(String text, String styleType) {
        if (text == null || text.trim().isEmpty()) {
            return 10f;
        }
        int charsPerLine;
        switch (styleType) {
            case "TITLE":
                charsPerLine = 76;
                break;
            case "SECTION":
                charsPerLine = 90;
                break;
            case "IMPORTANT":
                charsPerLine = 86;
                break;
            default:
                charsPerLine = 94;
                break;
        }
        int wrappedLines = 0;
        for (String seg : text.split("\n", -1)) {
            wrappedLines += Math.max(1, (int) Math.ceil((double) seg.length() / charsPerLine));
        }
        switch (styleType) {
            case "TITLE":
                return Math.max(28f, wrappedLines * 22f + 8f);
            case "SECTION":
                return Math.max(24f, wrappedLines * 20f + 6f);
            case "IMPORTANT":
                return Math.max(22f, wrappedLines * 18f + 10f);
            default:
                return Math.max(22f, wrappedLines * 18f + 8f);
        }
    }

    private static void buildCampusSheet(
            XSSFWorkbook wb, String sheetName, String campusTitle, List<ProgramItem> programs, TemplateStyles styles) {

        XSSFSheet sheet = wb.createSheet(sheetName);
        sheet.setDisplayGridlines(true);

        // Row 1: Institution banner
        Row r0 = sheet.createRow(0);
        r0.setHeightInPoints(24);
        Cell c0 = r0.createCell(0);
        c0.setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
        c0.setCellStyle(styles.orgTitle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 5));

        // Row 2: Sheet title
        Row r1 = sheet.createRow(1);
        r1.setHeightInPoints(28f);
        Cell c1 = r1.createCell(0);
        c1.setCellValue("BIỂU MẪU NHẬP LIỆU KPI T1.03 — TỶ LỆ SINH VIÊN TỐT NGHIỆP ĐÚNG HẠN (" + campusTitle + ")");
        c1.setCellStyle(styles.sheetTitle);
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 5));

        // Row 3: Spacer
        Row r2 = sheet.createRow(2);
        r2.setHeightInPoints(8);

        // Row 4 (index 3): Table Header
        Row headerRow = sheet.createRow(3);
        headerRow.setHeightInPoints(34f);
        String[] headers = {
            "TT",
            "Mã ngành /\nCTĐT",
            "Tên ngành / Chương trình đào tạo (Hệ Đại học)",
            "Khối ngành",
            "Số SV tốt nghiệp\nđúng hạn",
            "Tổng sinh viên khóa học"
        };
        for (int col = 0; col < headers.length; col++) {
            Cell cell = headerRow.createCell(col);
            cell.setCellValue(headers[col]);
            cell.setCellStyle(col >= 4 ? styles.headerNumeric : styles.headerMain);
        }

        // Row 5 (index 4): Single sample row (TT = 1); numeric cells kept blank so untouched sample row never injects fake data
        int startRow = 4;
        ProgramItem sample = selectSampleProgram(programs);
        Row sampleRow = sheet.createRow(startRow);
        sampleRow.setHeightInPoints(22f);
        boolean isEcon = "KINH_TE".equalsIgnoreCase(sample.facultyGroup);

        Cell scTt = sampleRow.createCell(0);
        scTt.setCellValue(1);
        scTt.setCellStyle(styles.editableCenter);

        Cell scCode = sampleRow.createCell(1);
        scCode.setCellValue(sample.code);
        scCode.setCellStyle(styles.lockedCenterBold);

        Cell scName = sampleRow.createCell(2);
        scName.setCellValue(sample.name);
        scName.setCellStyle(styles.lockedLeft);

        Cell scGroup = sampleRow.createCell(3);
        scGroup.setCellValue(facultyGroupDisplayLabel(sample.facultyGroup));
        scGroup.setCellStyle(isEcon ? styles.groupEcon : styles.groupTech);

        for (int col = 4; col <= 5; col++) {
            Cell numCell = sampleRow.createCell(col);
            numCell.setBlank();
            numCell.setCellStyle(styles.editableInt);
        }

        // Rows 6..44 (indices 5..43): 39 blank rows underneath with TT = 2..40 for pasting campus-specific programs
        for (int tt = 2; tt <= 40; tt++) {
            Row row = sheet.createRow(startRow + tt - 1);
            row.setHeightInPoints(21f);
            Cell cTt = row.createCell(0);
            cTt.setCellValue(tt);
            cTt.setCellStyle(styles.editableCenter);
            Cell cCode = row.createCell(1);
            cCode.setBlank();
            cCode.setCellStyle(styles.editableCenter);
            Cell cName = row.createCell(2);
            cName.setBlank();
            cName.setCellStyle(styles.editableText);
            Cell cGroup = row.createCell(3);
            cGroup.setBlank();
            cGroup.setCellStyle(styles.editableCenter);
            for (int col = 4; col <= 5; col++) {
                Cell numCell = row.createCell(col);
                numCell.setBlank();
                numCell.setCellStyle(styles.editableInt);
            }
        }

        // Dropdown validation for Khối ngành column (rows 5 to 150)
        DataValidationHelper dvHelper = sheet.getDataValidationHelper();
        DataValidationConstraint dvConstraint = dvHelper.createExplicitListConstraint(
            new String[]{GROUP_LABEL_TECH, GROUP_LABEL_ECON}
        );
        CellRangeAddressList groupRange = new CellRangeAddressList(startRow, 149, 3, 3);
        DataValidation validation = dvHelper.createValidation(dvConstraint, groupRange);
        validation.setShowErrorBox(false);
        sheet.addValidationData(validation);

        // Freeze header rows (Rows 1-4)
        sheet.createFreezePane(0, 4);

        // Column widths
        sheet.setColumnWidth(0, 1600);  // TT
        sheet.setColumnWidth(1, 3800);  // Mã ngành / CTĐT
        sheet.setColumnWidth(2, 14500); // Tên ngành / Chương trình đào tạo (Hệ Đại học)
        sheet.setColumnWidth(3, 5200);  // Khối ngành
        sheet.setColumnWidth(4, 5600);  // Số SV tốt nghiệp đúng hạn
        sheet.setColumnWidth(5, 6000);  // Tổng sinh viên khóa học
    }

    private static void buildGuideSheet(XSSFWorkbook wb, TemplateStyles styles) {
        XSSFSheet ws = wb.createSheet("Huongdan");
        ws.setColumnWidth(0, 34000);

        String[][] lines = {
            {"HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.03 — TỶ LỆ SINH VIÊN TỐT NGHIỆP ĐÚNG HẠN", "TITLE"},
            {"", "NORMAL"},
            {"1. CẤU TRÚC BIỂU MẪU (THEO TỪNG NGÀNH / CHƯƠNG TRÌNH ĐÀO TẠO ĐẠI HỌC)", "SECTION"},
            {"   • Sheet \"HN\": Dành cho Cơ sở Hà Nội (BVH).", "NORMAL"},
            {"   • Sheet \"HCM\": Dành cho Cơ sở TP. Hồ Chí Minh (BVS).", "NORMAL"},
            {"   • Do danh mục ngành/CTĐT giữa Cơ sở Hà Nội (HN) và Cơ sở TP. Hồ Chí Minh (HCM) không hoàn toàn giống nhau, mỗi sheet chỉ giữ lại 1 dòng mẫu đầu tiên (TT = 1) và các dòng trống đã đánh số TT phía dưới để đơn vị dán (paste) hoặc nhập danh sách ngành/CTĐT thực tế của từng cơ sở.", "NORMAL"},
            {"   • Chọn Khối ngành tương ứng (\"Khối Kỹ thuật\" hoặc \"Khối Kinh tế & TT\") tại cột D cho từng ngành/CTĐT.", "NORMAL"},
            {"", "NORMAL"},
            {"2. QUY TẮC NHẬP SỐ LIỆU (CHỈ NHẬP SỐ NGUYÊN — KHÔNG NHẬP TỶ LỆ %)", "SECTION"},
            {"   • Chỉ điền số lượng (số nguyên ≥ 0) vào 2 cột: \"Số SV tốt nghiệp đúng hạn\" và \"Tổng sinh viên khóa học\".", "NORMAL"},
            {"   • KHÔNG cần nhập cột tỷ lệ (%) hay công thức cộng tổng — hệ thống tự động tính toàn bộ tỷ lệ (%) theo từng ngành, từng khối ngành, từng cơ sở và Toàn Học viện.", "NORMAL"},
            {"   • Các dòng trống (hoặc các ngành không phát sinh số liệu trong đợt hiện tại) có thể để trống, hệ thống sẽ tự động bỏ qua.", "NORMAL"},
            {"", "NORMAL"},
            {"3. QUY TRÌNH NHẬP THEO 2 ĐỢT TRONG CÙNG NĂM HỌC", "SECTION"},
            {"   • Đợt 1 (Tháng 5 – Khối Kỹ thuật): Điền số liệu các ngành Khối Kỹ thuật; các ngành Khối Kinh tế & TT có thể để trống.", "NORMAL"},
            {"   • Đợt 2 (Tháng 10 – Khối Kinh tế & TT + bổ sung Kỹ thuật): Điền đầy đủ số liệu Khối Kinh tế & TT.", "NORMAL"},
            {"   • Trường hợp có SV Khối Kỹ thuật lỡ Đợt 1 và xét tốt nghiệp bổ sung ở Đợt 2: Tại dòng ngành Kỹ thuật tương ứng ở file Đợt 2, CHỈ điền số SV tốt nghiệp đúng hạn BỔ SUNG của Đợt 2 (không nhập cộng dồn Đợt 1). Hệ thống sẽ tự cộng dồn SV tốt nghiệp giữa 2 đợt và giữ nguyên mẫu số Tổng sinh viên khóa học (không tính trùng).", "IMPORTANT"},
            {"", "NORMAL"},
            {"4. CÔNG THỨC TÍNH KPI T1.03", "SECTION"},
            {"   • KPI T1.03 = (Tổng Số SV tốt nghiệp đúng hạn Toàn Học viện) / (Tổng sinh viên khóa học Toàn Học viện) × 100%", "IMPORTANT"}
        };

        for (int i = 0; i < lines.length; i++) {
            Row r = ws.createRow(i);
            r.setHeightInPoints(estimateGuideRowHeight(lines[i][0], lines[i][1]));
            Cell c = r.createCell(0);
            c.setCellValue(lines[i][0]);
            if ("TITLE".equals(lines[i][1])) c.setCellStyle(styles.sheetTitle);
            else if ("SECTION".equals(lines[i][1])) c.setCellStyle(styles.guideSection);
            else if ("IMPORTANT".equals(lines[i][1])) c.setCellStyle(styles.guideImportant);
            else c.setCellStyle(styles.guideNormal);
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t103/upload - Upload filled Excel
    //    - Short form (default, long_form=false): 1-sheet whole-institute upload
    //    - Long form (long_form=true): HN & HCM vertical OR legacy horizontal upload
    //    for DOT_1 or DOT_2, persist only that batch, return combined aggregation
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadGraduationData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "cohort", required = false) String cohort,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam,
            @RequestParam(value = "batch_label", required = false) String batchLabelParam,
            @RequestParam(value = "milestone", required = false) String milestoneParam,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {

        boolean useLongForm = DEFAULT_LONG_FORM || longForm;
        if (!useLongForm) {
            return uploadShortGraduationData(file, period, batchCodeParam, batchLabelParam, uploadedBy);
        }

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

            Sheet hnSheet = findSheet(workbook, "HN", "Ha Noi", "Hà Nội");
            Sheet hcmSheet = findSheet(workbook, "HCM", "Ho Chi Minh", "Hồ Chí Minh");

            if (hnSheet == null && hcmSheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu 'HN' hoặc 'HCM' hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String normalizedPeriod = normalizePeriod(period);
            String batchCode = normalizeBatchCode(batchCodeParam);
            String batchLabel = (batchLabelParam != null && !batchLabelParam.trim().isEmpty())
                    ? batchLabelParam.trim()
                    : defaultBatchLabel(batchCode);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "upload.xlsx";

            // Parse HN & HCM sheets (auto-detect vertical vs legacy horizontal layout)
            SheetData hnData = (hnSheet != null) ? parseSheet(hnSheet, evaluator, "HN") : new SheetData("HN");
            SheetData hcmData = (hcmSheet != null) ? parseSheet(hcmSheet, evaluator, "HCM") : new SheetData("HCM");

            // Resolve cohort & milestone from explicit params -> parsed sheet metadata -> defaults
            String detectedCohort = firstNonEmpty(cohort, hnData.detectedCohort, hcmData.detectedCohort, "Khóa 2021");
            String detectedMilestone = firstNonEmpty(
                milestoneParam,
                hnData.detectedMilestone,
                hcmData.detectedMilestone,
                BATCH_DOT_2.equals(batchCode) ? "Đợt 2 (T10)" : "Đợt 1 (T5)"
            );

            String batchId = UUID.randomUUID().toString();

            // Compute single-batch aggregations
            FacultyGroupStats aggTechnical = aggregateFaculty(hnData.technical, hcmData.technical);
            FacultyGroupStats aggEconomics = aggregateFaculty(hnData.economics, hcmData.economics);
            FacultyGroupStats aggTotal = aggregateFaculty(aggTechnical, aggEconomics);
            FacultyGroupStats hnTotal = aggregateFaculty(hnData.technical, hnData.economics);
            FacultyGroupStats hcmTotal = aggregateFaculty(hcmData.technical, hcmData.economics);

            // Prepare database records for this specific batch
            List<SummaryRowToInsert> summaryRows = new ArrayList<>();
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HN", "KY_THUAT", hnData.technical));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HN", "KINH_TE", hnData.economics));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HN", "TONG_HOP", hnTotal));

            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HCM", "KY_THUAT", hcmData.technical));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HCM", "KINH_TE", hcmData.economics));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "HCM", "TONG_HOP", hcmTotal));

            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "ALL", "KY_THUAT", aggTechnical));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "ALL", "KINH_TE", aggEconomics));
            summaryRows.add(new SummaryRowToInsert(normalizedPeriod, detectedCohort, detectedMilestone, "ALL", "TONG_HOP", aggTotal));

            // Replace ONLY this batch for this period (preserve the other batch!)
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_graduation_data WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_major_breakdown WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );

            // Batch insert summary rows
            String insertSummarySql =
                "INSERT INTO dbo.kpi_t103_graduation_data " +
                "(period_code, cohort, graduation_milestone, campus, faculty_group, initial_students, final_students, " +
                " eligible_students, graduated_students, graduation_rate_by_final, graduation_rate_by_initial, " +
                " uploaded_by, batch_id, batch_code, batch_label, file_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    SummaryRowToInsert r = summaryRows.get(i);
                    ps.setNString(1, r.periodCode);
                    ps.setNString(2, r.cohort);
                    ps.setNString(3, r.milestone);
                    ps.setNString(4, r.campus);
                    ps.setNString(5, r.facultyGroup);
                    ps.setInt(6, r.stats.initialStudents);
                    ps.setInt(7, r.stats.finalStudents);
                    ps.setInt(8, r.stats.eligibleStudents);
                    ps.setInt(9, r.stats.graduatedStudents);
                    ps.setBigDecimal(10, java.math.BigDecimal.valueOf(r.stats.rateByFinal));
                    ps.setBigDecimal(11, java.math.BigDecimal.valueOf(r.stats.rateByInitial));
                    if (uploadedBy != null) ps.setInt(12, uploadedBy);
                    else ps.setNull(12, Types.INTEGER);
                    ps.setNString(13, batchId);
                    ps.setNString(14, batchCode);
                    ps.setNString(15, batchLabel);
                    ps.setNString(16, originalFilename);
                }

                @Override
                public int getBatchSize() {
                    return summaryRows.size();
                }
            });

            // Combine and insert non-empty Major breakdowns for this batch
            List<MajorRow> allMajors = new ArrayList<>();
            for (MajorRow m : hnData.majors) {
                if (!m.isAllZero()) allMajors.add(m);
            }
            for (MajorRow m : hcmData.majors) {
                if (!m.isAllZero()) allMajors.add(m);
            }

            final String finalCohort = detectedCohort;
            if (!allMajors.isEmpty()) {
                String insertMajorSql =
                    "INSERT INTO dbo.kpi_t103_major_breakdown " +
                    "(period_code, cohort, campus, faculty_group, major_code, major_name, initial_students, final_students, " +
                    " eligible_students, graduated_students, graduation_rate_by_final, graduation_rate_by_initial, batch_id, batch_code) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

                jdbcTemplate.batchUpdate(insertMajorSql, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        MajorRow m = allMajors.get(i);
                        ps.setNString(1, normalizedPeriod);
                        ps.setNString(2, finalCohort);
                        ps.setNString(3, m.campus);
                        ps.setNString(4, m.facultyGroup);
                        ps.setNString(5, truncate(m.majorCode, 50));
                        ps.setNString(6, truncate(m.majorName, 255));
                        ps.setInt(7, m.initialStudents);
                        ps.setInt(8, m.finalStudents);
                        ps.setInt(9, m.eligibleStudents);
                        ps.setInt(10, m.graduatedStudents);
                        ps.setBigDecimal(11, java.math.BigDecimal.valueOf(m.rateByFinal));
                        ps.setBigDecimal(12, java.math.BigDecimal.valueOf(m.rateByInitial));
                        ps.setNString(13, batchId);
                        ps.setNString(14, batchCode);
                    }

                    @Override
                    public int getBatchSize() {
                        return allMajors.size();
                    }
                });
            }

            // Reload all stored batches for this period and build combined school-year response
            JSONObject responseJson = buildPeriodResponse(normalizedPeriod, null, true);
            responseJson.put("uploaded_batch_code", batchCode);
            responseJson.put("uploaded_batch_label", batchLabel);
            responseJson.put("batch_id", batchId);
            responseJson.put("message",
                "Đã lưu " + batchLabel + " (" + originalFilename + ") thành công. " +
                "Tỷ lệ KPI T1.03 tổng hợp năm học: " + responseJson.optDouble("ratio", 0.0) + "%.");

            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error processing T1.03 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý file Excel T1.03: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    /**
     * Handle short-form whole-institute Excel upload for DOT_1 or DOT_2.
     * Required columns: Năm học, SV tốt nghiệp đúng thời hạn, Tổng SV khóa học.
     */
    private ResponseEntity<String> uploadShortGraduationData(
            MultipartFile file,
            String period,
            String batchCodeParam,
            String batchLabelParam,
            Integer uploadedBy) {

        JSONObject result = new JSONObject();
        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

            Sheet targetSheet = null;
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                String nm = normalizeText(workbook.getSheetName(i));
                if (nm.contains("huongdan") || nm.contains("huong dan") || nm.contains("guide")) {
                    continue;
                }
                targetSheet = workbook.getSheetAt(i);
                break;
            }
            if (targetSheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Locate header row containing Năm học, SV tốt nghiệp đúng thời hạn, Tổng SV khóa học
            int headerRowIdx = -1;
            int yearCol = -1;
            int graduatedCol = -1;
            int totalCol = -1;

            int maxScan = Math.min(targetSheet.getLastRowNum(), 12);
            for (int r = 0; r <= maxScan; r++) {
                Row row = targetSheet.getRow(r);
                if (row == null) continue;
                int yCol = -1, gCol = -1, tCol = -1;
                int lastCol = Math.min(row.getLastCellNum(), 20);
                for (int c = 0; c < lastCol; c++) {
                    String h = normalizeText(getCellString(row, c));
                    if (h.isEmpty()) continue;
                    if (yCol == -1 && (h.contains("nam hoc") || h.contains("ky bao cao") || h.contains("nam / ky"))) {
                        yCol = c;
                    } else if (gCol == -1 && h.contains("tot nghiep")) {
                        gCol = c;
                    } else if (tCol == -1 && (h.contains("tong sv") || h.contains("khoa hoc") || h.contains("cuoi khoa") || h.contains("tong so sv"))) {
                        tCol = c;
                    }
                }
                if (yCol >= 0 && gCol >= 0 && tCol >= 0) {
                    headerRowIdx = r;
                    yearCol = yCol;
                    graduatedCol = gCol;
                    totalCol = tCol;
                    break;
                }
            }

            if (headerRowIdx < 0) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy đủ các cột bắt buộc: 'Năm học', 'SV tốt nghiệp đúng thời hạn', 'Tổng SV khóa học'. Vui lòng sử dụng file mẫu T1.03 mới.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String normalizedPeriod = normalizePeriod(period);
            String expectedSchoolYear = extractSchoolYear(normalizedPeriod);
            String batchCode = normalizeBatchCode(batchCodeParam);
            String batchLabel = (batchLabelParam != null && !batchLabelParam.trim().isEmpty())
                    ? batchLabelParam.trim()
                    : defaultShortBatchLabel(batchCode);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "upload.xlsx";

            // Read non-empty data rows and enforce single matching school year
            List<String> distinctYears = new ArrayList<>();
            int validRows = 0;
            int graduatedStudents = 0;
            int totalCourseStudents = 0;
            String firstRowYear = null;

            for (int r = headerRowIdx + 1; r <= targetSheet.getLastRowNum(); r++) {
                Row row = targetSheet.getRow(r);
                if (row == null) continue;
                String firstCellNorm = normalizeText(getCellString(row, 0));
                if (firstCellNorm.startsWith("ghi chu") || firstCellNorm.startsWith("luu y") || firstCellNorm.startsWith("huong dan")) {
                    break;
                }
                String rawYear = getCellString(row, yearCol).trim();
                String rawGrad = getRawCellText(row, graduatedCol, evaluator).trim();
                String rawTot = getRawCellText(row, totalCol, evaluator).trim();

                if (rawYear.isEmpty() && rawGrad.isEmpty() && rawTot.isEmpty()) {
                    continue;
                }
                // Ignore trailing blank rows with only STT or notes
                if (rawGrad.isEmpty() && rawTot.isEmpty()) {
                    if (rawYear.isEmpty()) continue;
                    // Year filled but both numbers missing
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": Vui lòng nhập số liệu 'SV tốt nghiệp đúng thời hạn' và 'Tổng SV khóa học'.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                String rowSchoolYear = rawYear.isEmpty() ? expectedSchoolYear : normalizeSchoolYearLabel(rawYear);
                if (rowSchoolYear == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": Giá trị Năm học '" + rawYear + "' không hợp lệ (ví dụ: 2025-2026).");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (!distinctYears.contains(rowSchoolYear)) {
                    distinctYears.add(rowSchoolYear);
                }
                if (firstRowYear == null) firstRowYear = rowSchoolYear;

                Integer gVal = parseNonNegativeStrictInt(row, graduatedCol, evaluator);
                Integer tVal = parseNonNegativeStrictInt(row, totalCol, evaluator);
                if (gVal == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": 'SV tốt nghiệp đúng thời hạn' phải là số nguyên không âm.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (tVal == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": 'Tổng SV khóa học' phải là số nguyên không âm.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                graduatedStudents = gVal;
                totalCourseStudents = tVal;
                validRows++;
            }

            if (validRows == 0) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel chưa có dòng dữ liệu nào. Vui lòng nhập số liệu vào dòng 5.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (distinctYears.size() > 1) {
                result.put("status", "ERROR");
                result.put("message", "Mỗi tệp Excel chỉ được khai báo dữ liệu cho đúng 1 năm học (tìm thấy: " + String.join(", ", distinctYears) + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (validRows > 1) {
                result.put("status", "ERROR");
                result.put("message", "Biểu mẫu rút gọn T1.03 chỉ chấp nhận 1 dòng số liệu toàn Học viện cho mỗi đợt.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (period != null && !period.trim().isEmpty() && firstRowYear != null && !firstRowYear.equals(expectedSchoolYear)) {
                result.put("status", "ERROR");
                result.put("message", "Năm học trong tệp (" + firstRowYear + ") không khớp với kỳ dữ liệu đang chọn trên thẻ KPI (" + expectedSchoolYear + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (graduatedStudents == 0 && totalCourseStudents == 0) {
                result.put("status", "ERROR");
                result.put("message", "Số liệu 'SV tốt nghiệp đúng thời hạn' và 'Tổng SV khóa học' không được đồng thời bằng 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (BATCH_DOT_1.equals(batchCode) && totalCourseStudents <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tại Đợt 1, 'Tổng SV khóa học' phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double rateByFinal = totalCourseStudents > 0 ? round2(graduatedStudents * 100.0 / totalCourseStudents) : 0.0;
            String batchId = UUID.randomUUID().toString();

            // Replace ONLY this batch for this period (preserve the other batch!)
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_graduation_data WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_major_breakdown WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );

            String insertSummarySql =
                "INSERT INTO dbo.kpi_t103_graduation_data " +
                "(period_code, cohort, graduation_milestone, campus, faculty_group, initial_students, final_students, " +
                " eligible_students, graduated_students, graduation_rate_by_final, graduation_rate_by_initial, " +
                " uploaded_by, batch_id, batch_code, batch_label, file_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            final int gFinal = graduatedStudents;
            final int tFinal = totalCourseStudents;
            final double rFinal = rateByFinal;
            final String cohortVal = firstRowYear != null ? firstRowYear : expectedSchoolYear;

            jdbcTemplate.update(insertSummarySql, ps -> {
                ps.setNString(1, normalizedPeriod);
                ps.setNString(2, cohortVal);
                ps.setNString(3, batchLabel);
                ps.setNString(4, "ALL");
                ps.setNString(5, "TONG_HOP");
                ps.setInt(6, 0);
                ps.setInt(7, tFinal);
                ps.setInt(8, 0);
                ps.setInt(9, gFinal);
                ps.setBigDecimal(10, java.math.BigDecimal.valueOf(rFinal));
                ps.setBigDecimal(11, java.math.BigDecimal.ZERO);
                if (uploadedBy != null) ps.setInt(12, uploadedBy);
                else ps.setNull(12, Types.INTEGER);
                ps.setNString(13, batchId);
                ps.setNString(14, batchCode);
                ps.setNString(15, batchLabel);
                ps.setNString(16, originalFilename);
            });

            JSONObject responseJson = buildPeriodResponse(normalizedPeriod, null, true);
            responseJson.put("uploaded_batch_code", batchCode);
            responseJson.put("uploaded_batch_label", batchLabel);
            responseJson.put("batch_id", batchId);
            responseJson.put("message",
                "Đã lưu " + batchLabel + " (" + originalFilename + ") thành công. " +
                "Tỷ lệ KPI T1.03 tổng hợp năm học: " + responseJson.optDouble("ratio", 0.0) + "%.");

            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error processing short-form T1.03 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý file Excel T1.03: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private static String normalizeSchoolYearLabel(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(20\\d{2})\\s*[-–_/]\\s*(20\\d{2})").matcher(raw.trim());
        if (m.find()) {
            return m.group(1) + "-" + m.group(2);
        }
        return null;
    }

    private static String getRawCellText(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return "";
        Cell cell = row.getCell(col);
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.BLANK) return "";
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null || cv.getCellType() == CellType.BLANK) return "";
                if (cv.getCellType() == CellType.NUMERIC) return String.valueOf(cv.getNumberValue());
                if (cv.getCellType() == CellType.STRING) return cv.getStringValue();
                return "";
            }
            if (type == CellType.NUMERIC) return String.valueOf(cell.getNumericCellValue());
            if (type == CellType.STRING) return cell.getStringCellValue();
        } catch (Exception ignored) {
        }
        return "";
    }

    private static Integer parseNonNegativeStrictInt(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return 0;
        Cell cell = row.getCell(col);
        if (cell == null || cell.getCellType() == CellType.BLANK) return 0;
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null || cv.getCellType() == CellType.BLANK) return 0;
                if (cv.getCellType() == CellType.NUMERIC) {
                    double v = cv.getNumberValue();
                    if (v < 0 || Math.abs(v - Math.rint(v)) > 1e-6) return null;
                    return (int) Math.round(v);
                }
                if (cv.getCellType() == CellType.STRING) {
                    return parseNonNegativeIntString(cv.getStringValue());
                }
                return null;
            }
            if (type == CellType.NUMERIC) {
                double v = cell.getNumericCellValue();
                if (v < 0 || Math.abs(v - Math.rint(v)) > 1e-6) return null;
                return (int) Math.round(v);
            }
            if (type == CellType.STRING) {
                return parseNonNegativeIntString(cell.getStringCellValue());
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static Integer parseNonNegativeIntString(String s) {
        if (s == null) return 0;
        String trimmed = s.trim();
        if (trimmed.isEmpty()) return 0;
        String clean = trimmed.replace(",", "").replace(" ", "").replace(".", "");
        if (!clean.matches("\\d+")) return null;
        try {
            return Integer.parseInt(clean);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t103/data?period=SCHOOLYEAR_2025-2026[&batch_code=ALL|DOT_1|DOT_2][&exact_period=false]
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getGraduationData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam,
            @RequestParam(value = "exact_period", defaultValue = "false") boolean exactPeriod) {

        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period);
            String resolvedPeriod = resolveStoredPeriod(normalizedPeriod, period, exactPeriod);

            if (resolvedPeriod == null) {
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Chưa có dữ liệu tốt nghiệp cho chu kỳ " + period);
                return ResponseEntity.ok(result.toString());
            }

            String filterBatch = null;
            if (batchCodeParam != null && !batchCodeParam.trim().isEmpty()
                    && !"ALL".equalsIgnoreCase(batchCodeParam.trim())) {
                filterBatch = normalizeBatchCode(batchCodeParam);
            }

            JSONObject responseJson = buildPeriodResponse(resolvedPeriod, filterBatch, exactPeriod);
            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error retrieving T1.03 graduation data", e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. DELETE /kpi/t103/data?period=SCHOOLYEAR_2025-2026[&batch_code=DOT_1|DOT_2|ALL]
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteGraduationData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam) {

        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period);
            boolean deleteAll = (batchCodeParam == null || batchCodeParam.trim().isEmpty()
                    || "ALL".equalsIgnoreCase(batchCodeParam.trim()));

            if (deleteAll) {
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t103_graduation_data WHERE period_code = ? OR period_code = ?",
                    normalizedPeriod, period
                );
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t103_major_breakdown WHERE period_code = ? OR period_code = ?",
                    normalizedPeriod, period
                );
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Đã xóa toàn bộ dữ liệu tốt nghiệp T1.03 cho chu kỳ " + normalizedPeriod + ".");
                return ResponseEntity.ok(result.toString());
            }

            String batchCode = normalizeBatchCode(batchCodeParam);
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_graduation_data WHERE (period_code = ? OR period_code = ?) AND batch_code = ?",
                normalizedPeriod, period, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t103_major_breakdown WHERE (period_code = ? OR period_code = ?) AND batch_code = ?",
                normalizedPeriod, period, batchCode
            );

            String remainingPeriod = resolveStoredPeriod(normalizedPeriod, period, true);
            if (remainingPeriod == null) {
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("deleted_batch_code", batchCode);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Đã xóa " + defaultBatchLabel(batchCode) + ". Hiện chưa còn đợt dữ liệu nào.");
                return ResponseEntity.ok(result.toString());
            }

            JSONObject updated = buildPeriodResponse(remainingPeriod, null, true);
            updated.put("deleted_batch_code", batchCode);
            updated.put("message", "Đã xóa " + defaultBatchLabel(batchCode) + " và cập nhật lại số liệu tổng hợp năm học.");
            return ResponseEntity.ok(updated.toString());

        } catch (Exception e) {
            log.error("Error deleting T1.03 graduation data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu T1.03: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Period resolution & Response builder
    // -------------------------------------------------------------------------
    private String resolveStoredPeriod(String normalizedPeriod, String rawPeriod, boolean exactPeriod) {
        List<String> exact = jdbcTemplate.queryForList(
            "SELECT TOP 1 period_code FROM dbo.kpi_t103_graduation_data WHERE period_code = ? OR period_code = ? ORDER BY id DESC",
            String.class, normalizedPeriod, rawPeriod
        );
        if (!exact.isEmpty()) {
            return exact.get(0);
        }

        Matcher syM = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(rawPeriod != null ? rawPeriod : normalizedPeriod);
        if (syM.find()) {
            String pattern = "%" + syM.group(1) + "-" + syM.group(2) + "%";
            List<String> matched = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code FROM dbo.kpi_t103_graduation_data WHERE period_code LIKE ? ORDER BY id DESC",
                String.class, pattern
            );
            if (!matched.isEmpty()) {
                return matched.get(0);
            }
        }

        if (!exactPeriod) {
            List<String> latest = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code FROM dbo.kpi_t103_graduation_data ORDER BY id DESC",
                String.class
            );
            if (!latest.isEmpty()) {
                return latest.get(0);
            }
        }
        return null;
    }

    private JSONObject buildPeriodResponse(String resolvedPeriod, String filterBatchCode, boolean exactPeriod) {
        String summarySql =
            "SELECT batch_code, batch_label, file_name, uploaded_at, uploaded_by, cohort, graduation_milestone, " +
            "       campus, faculty_group, initial_students, final_students, eligible_students, graduated_students, " +
            "       graduation_rate_by_final, graduation_rate_by_initial " +
            "FROM dbo.kpi_t103_graduation_data " +
            "WHERE period_code = ? " +
            "ORDER BY batch_code, campus, faculty_group";

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(summarySql, resolvedPeriod);

        if (summaryRows.isEmpty()) {
            JSONObject empty = new JSONObject();
            empty.put("status", "EMPTY");
            empty.put("period_code", resolvedPeriod);
            empty.put("batch_count", 0);
            empty.put("batches", new JSONArray());
            empty.put("message", "Chưa có dữ liệu tốt nghiệp cho chu kỳ " + resolvedPeriod);
            return empty;
        }

        String majorSql =
            "SELECT batch_code, campus, faculty_group, major_code, major_name, initial_students, final_students, " +
            "       eligible_students, graduated_students, graduation_rate_by_final, graduation_rate_by_initial " +
            "FROM dbo.kpi_t103_major_breakdown " +
            "WHERE period_code = ? " +
            "ORDER BY batch_code, campus, faculty_group, major_code, major_name";

        List<Map<String, Object>> majorRows = jdbcTemplate.queryForList(majorSql, resolvedPeriod);

        Map<String, BatchSnapshot> batchMap = new LinkedHashMap<>();
        for (Map<String, Object> r : summaryRows) {
            String bCode = normalizeBatchCode(r.get("batch_code") != null ? String.valueOf(r.get("batch_code")) : BATCH_DOT_1);
            BatchSnapshot snap = batchMap.computeIfAbsent(bCode, k -> {
                BatchSnapshot s = new BatchSnapshot(k);
                s.batchLabel = r.get("batch_label") != null && !String.valueOf(r.get("batch_label")).trim().isEmpty()
                        ? String.valueOf(r.get("batch_label"))
                        : defaultBatchLabel(k);
                s.fileName = r.get("file_name") != null ? String.valueOf(r.get("file_name")) : null;
                s.uploadedAt = r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : null;
                s.uploadedBy = r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null;
                s.cohort = r.get("cohort") != null ? String.valueOf(r.get("cohort")) : "Khóa 2021";
                s.milestone = r.get("graduation_milestone") != null ? String.valueOf(r.get("graduation_milestone")) : "";
                return s;
            });

            String campus = r.get("campus") != null ? String.valueOf(r.get("campus")).toUpperCase(Locale.ROOT) : "";
            String fg = r.get("faculty_group") != null ? String.valueOf(r.get("faculty_group")).toUpperCase(Locale.ROOT) : "";
            FacultyGroupStats stats = rowToStats(r);

            if ("HN".equals(campus)) {
                snap.hasCampusRows = true;
                if ("KY_THUAT".equals(fg)) snap.hnTechnical = stats;
                else if ("KINH_TE".equals(fg)) snap.hnEconomics = stats;
                else if ("TONG_HOP".equals(fg)) snap.hnTotal = stats;
            } else if ("HCM".equals(campus)) {
                snap.hasCampusRows = true;
                if ("KY_THUAT".equals(fg)) snap.hcmTechnical = stats;
                else if ("KINH_TE".equals(fg)) snap.hcmEconomics = stats;
                else if ("TONG_HOP".equals(fg)) snap.hcmTotal = stats;
            } else if ("ALL".equals(campus)) {
                if ("KY_THUAT".equals(fg)) snap.allTechnical = stats;
                else if ("KINH_TE".equals(fg)) snap.allEconomics = stats;
                else if ("TONG_HOP".equals(fg)) snap.allTotal = stats;
            }
        }

        for (Map<String, Object> m : majorRows) {
            String bCode = normalizeBatchCode(m.get("batch_code") != null ? String.valueOf(m.get("batch_code")) : BATCH_DOT_1);
            BatchSnapshot snap = batchMap.get(bCode);
            if (snap == null) continue;
            MajorRow mr = new MajorRow();
            mr.campus = m.get("campus") != null ? String.valueOf(m.get("campus")) : "";
            mr.facultyGroup = m.get("faculty_group") != null ? String.valueOf(m.get("faculty_group")) : "KY_THUAT";
            mr.majorCode = m.get("major_code") != null ? String.valueOf(m.get("major_code")) : "";
            mr.majorName = m.get("major_name") != null ? String.valueOf(m.get("major_name")) : "";
            mr.initialStudents = toInt(m.get("initial_students"));
            mr.finalStudents = toInt(m.get("final_students"));
            mr.eligibleStudents = toInt(m.get("eligible_students"));
            mr.graduatedStudents = toInt(m.get("graduated_students"));
            mr.rateByFinal = toDouble(m.get("graduation_rate_by_final"));
            mr.rateByInitial = toDouble(m.get("graduation_rate_by_initial"));
            snap.majors.add(mr);
        }

        List<BatchSnapshot> orderedBatches = new ArrayList<>();
        if (batchMap.containsKey(BATCH_DOT_1)) orderedBatches.add(batchMap.get(BATCH_DOT_1));
        if (batchMap.containsKey(BATCH_DOT_2)) orderedBatches.add(batchMap.get(BATCH_DOT_2));
        for (Map.Entry<String, BatchSnapshot> entry : batchMap.entrySet()) {
            if (!BATCH_DOT_1.equals(entry.getKey()) && !BATCH_DOT_2.equals(entry.getKey())) {
                orderedBatches.add(entry.getValue());
            }
        }

        List<BatchSnapshot> targetBatches = orderedBatches;
        if (filterBatchCode != null && batchMap.containsKey(filterBatchCode)) {
            targetBatches = Collections.singletonList(batchMap.get(filterBatchCode));
        }

        CombinedResult combined = combineBatches(targetBatches);

        JSONArray batchesArr = new JSONArray();
        for (BatchSnapshot snap : orderedBatches) {
            batchesArr.put(batchSnapshotToJson(snap));
        }

        JSONArray warningsArr = new JSONArray();
        for (String w : combined.warnings) {
            warningsArr.put(w);
        }

        JSONObject result = new JSONObject();
        result.put("status", "SUCCESS");
        result.put("period_code", resolvedPeriod);
        result.put("cohort", combined.cohort);
        result.put("milestone", combined.milestone);
        result.put("kpi_code", "T1.03");
        result.put("batch_count", orderedBatches.size());
        result.put("is_complete", orderedBatches.size() >= 2);
        result.put("is_short_form", isShortFormBatches(orderedBatches));
        result.put("selected_batch", filterBatchCode != null ? filterBatchCode : "ALL");
        result.put("ratio", combined.allTotal.rateByFinal);
        result.put("ratio_by_initial", combined.allTotal.rateByInitial);
        result.put("calc_note", combined.calcNote);
        result.put("warnings", warningsArr);
        result.put("summary", buildSummaryJson(combined.allTotal, combined.allTechnical, combined.allEconomics));
        result.put("campus_breakdown", buildCampusJson(
            combined.hnTechnical, combined.hnEconomics, combined.hnTotal,
            combined.hcmTechnical, combined.hcmEconomics, combined.hcmTotal
        ));
        result.put("majors", majorsToJsonArray(combined.majors));
        result.put("batches", batchesArr);

        return result;
    }

    private static boolean hasNonZeroStats(FacultyGroupStats s) {
        return s != null && (s.initialStudents > 0 || s.finalStudents > 0 || s.eligibleStudents > 0 || s.graduatedStudents > 0);
    }

    private static boolean isShortFormBatches(List<BatchSnapshot> batches) {
        if (batches == null || batches.isEmpty()) return false;
        for (BatchSnapshot b : batches) {
            if (b.hasCampusRows
                    || (b.majors != null && !b.majors.isEmpty())
                    || hasNonZeroStats(b.hnTechnical) || hasNonZeroStats(b.hnEconomics)
                    || hasNonZeroStats(b.hcmTechnical) || hasNonZeroStats(b.hcmEconomics)) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Pure Aggregation Engine (package-private for unit testing)
    // -------------------------------------------------------------------------
    static CombinedResult combineBatches(List<BatchSnapshot> batches) {
        CombinedResult res = new CombinedResult();
        if (batches == null || batches.isEmpty()) {
            return res;
        }

        // Short-form mode: whole-institute only (no HN/HCM campus rows and no major breakdown)
        if (isShortFormBatches(batches)) {
            int totalGraduated = 0;
            int totalStudents = 0;
            LinkedHashSet<String> cohorts = new LinkedHashSet<>();
            LinkedHashSet<String> labels = new LinkedHashSet<>();
            for (BatchSnapshot b : batches) {
                if (b.cohort != null && !b.cohort.trim().isEmpty()) cohorts.add(b.cohort.trim());
                labels.add(b.batchLabel != null && !b.batchLabel.trim().isEmpty()
                    ? b.batchLabel.trim()
                    : defaultShortBatchLabel(b.batchCode));
                if (b.allTotal != null) {
                    totalGraduated += b.allTotal.graduatedStudents;
                    totalStudents += b.allTotal.finalStudents;
                }
            }
            res.cohort = cohorts.isEmpty() ? "" : String.join(" / ", cohorts);
            res.milestone = String.join(" + ", labels);

            FacultyGroupStats agg = new FacultyGroupStats();
            agg.graduatedStudents = totalGraduated;
            agg.finalStudents = totalStudents;
            recomputeFacultyRates(agg);
            res.allTotal = agg;

            if (totalStudents > 0 && totalGraduated > totalStudents) {
                res.warnings.add(String.format(
                    "Tổng SV tốt nghiệp đúng thời hạn (%,d) vượt quá Tổng SV khóa học (%,d) — vui lòng kiểm tra lại số liệu các đợt.",
                    totalGraduated, totalStudents
                ));
            }

            if (batches.size() == 1) {
                BatchSnapshot b = batches.get(0);
                String lbl = b.batchLabel != null && !b.batchLabel.trim().isEmpty()
                    ? b.batchLabel.trim()
                    : defaultShortBatchLabel(b.batchCode);
                String fileRef = (b.fileName != null && !b.fileName.isEmpty()) ? (" - \"" + b.fileName + "\"") : "";
                res.calcNote = String.format(
                    "[Tự động từ %s%s]: Toàn Học viện tốt nghiệp đúng thời hạn: %,d / %,d SV khóa học → Tỷ lệ T1.03: %.2f%%.",
                    lbl, fileRef, totalGraduated, totalStudents, agg.rateByFinal
                );
            } else {
                res.calcNote = String.format(
                    "[Tự động tổng hợp %d đợt (%s)]: Toàn Học viện tốt nghiệp đúng thời hạn: %,d / %,d SV khóa học → Tỷ lệ T1.03: %.2f%%.",
                    batches.size(), String.join(" + ", labels), totalGraduated, totalStudents, agg.rateByFinal
                );
            }
            return res;
        }

        if (batches.size() == 1) {
            BatchSnapshot b = batches.get(0);
            res.cohort = b.cohort != null ? b.cohort : "Khóa 2021";
            res.milestone = b.milestone != null ? b.milestone : "";
            res.hnTechnical = copyStats(b.hnTechnical);
            res.hnEconomics = copyStats(b.hnEconomics);
            res.hnTotal = b.hnTotal != null ? copyStats(b.hnTotal) : aggregateFaculty(res.hnTechnical, res.hnEconomics);
            res.hcmTechnical = copyStats(b.hcmTechnical);
            res.hcmEconomics = copyStats(b.hcmEconomics);
            res.hcmTotal = b.hcmTotal != null ? copyStats(b.hcmTotal) : aggregateFaculty(res.hcmTechnical, res.hcmEconomics);
            res.allTechnical = b.allTechnical != null ? copyStats(b.allTechnical) : aggregateFaculty(res.hnTechnical, res.hcmTechnical);
            res.allEconomics = b.allEconomics != null ? copyStats(b.allEconomics) : aggregateFaculty(res.hnEconomics, res.hcmEconomics);
            res.allTotal = b.allTotal != null ? copyStats(b.allTotal) : aggregateFaculty(res.allTechnical, res.allEconomics);
            res.majors = new ArrayList<>(b.majors);

            checkSanityWarnings(res);

            String fileRef = (b.fileName != null && !b.fileName.isEmpty()) ? (" - \"" + b.fileName + "\"") : "";
            res.calcNote = String.format(
                "[Tự động từ %s%s]: Toàn học viện tốt nghiệp: %,d / %,d SV cuối khóa (Khối Kỹ thuật: %,d/%,d = %.2f%%, Khối Kinh tế: %,d/%,d = %.2f%%) → Tỷ lệ tốt nghiệp đúng hạn T1.03: %.2f%%.",
                b.batchLabel != null ? b.batchLabel : defaultBatchLabel(b.batchCode),
                fileRef,
                res.allTotal.graduatedStudents, res.allTotal.finalStudents,
                res.allTechnical.graduatedStudents, res.allTechnical.finalStudents, res.allTechnical.rateByFinal,
                res.allEconomics.graduatedStudents, res.allEconomics.finalStudents, res.allEconomics.rateByFinal,
                res.allTotal.rateByFinal
            );
            return res;
        }

        LinkedHashSet<String> cohorts = new LinkedHashSet<>();
        LinkedHashSet<String> milestones = new LinkedHashSet<>();
        for (BatchSnapshot b : batches) {
            if (b.cohort != null && !b.cohort.trim().isEmpty()) cohorts.add(b.cohort.trim());
            if (b.milestone != null && !b.milestone.trim().isEmpty()) milestones.add(b.milestone.trim());
        }
        res.cohort = cohorts.isEmpty() ? "Khóa 2021" : String.join(" / ", cohorts);
        res.milestone = milestones.isEmpty() ? "Đợt 1 + Đợt 2" : String.join(" + ", milestones);

        // Combine majors per (campus, facultyGroup, majorCode, normalizedMajorName) so distinct tracks
        // sharing the same 7-digit MOET code (e.g., 7480201 Đại trà vs 7480201 hệ CLC) stay separate
        Map<String, MajorRow> majorAggMap = new LinkedHashMap<>();
        for (BatchSnapshot b : batches) {
            for (MajorRow m : b.majors) {
                String campusKey = m.campus != null ? m.campus.trim().toUpperCase(Locale.ROOT) : "";
                String groupKey = m.facultyGroup != null ? m.facultyGroup.trim().toUpperCase(Locale.ROOT) : "KY_THUAT";
                String codeKey = m.majorCode != null ? m.majorCode.trim().toUpperCase(Locale.ROOT) : "";
                String nameKey = normalizeText(m.majorName);
                String key = campusKey + "|" + groupKey + "|" + codeKey + "|" + nameKey;

                MajorRow agg = majorAggMap.get(key);
                if (agg == null) {
                    agg = new MajorRow();
                    agg.campus = m.campus;
                    agg.facultyGroup = groupKey;
                    agg.majorCode = m.majorCode;
                    agg.majorName = m.majorName;
                    majorAggMap.put(key, agg);
                }
                if ((agg.majorName == null || agg.majorName.isEmpty()) && m.majorName != null) {
                    agg.majorName = m.majorName;
                }
                agg.initialStudents = Math.max(agg.initialStudents, m.initialStudents);
                agg.finalStudents = Math.max(agg.finalStudents, m.finalStudents);
                agg.eligibleStudents += m.eligibleStudents;
                agg.graduatedStudents += m.graduatedStudents;
            }
        }
        for (MajorRow agg : majorAggMap.values()) {
            recomputeMajorRates(agg);
            res.majors.add(agg);
        }

        res.hnTechnical = combineCampusFaculty(batches, "HN", "KY_THUAT", res.majors);
        res.hnEconomics = combineCampusFaculty(batches, "HN", "KINH_TE", res.majors);
        res.hcmTechnical = combineCampusFaculty(batches, "HCM", "KY_THUAT", res.majors);
        res.hcmEconomics = combineCampusFaculty(batches, "HCM", "KINH_TE", res.majors);

        res.hnTotal = aggregateFaculty(res.hnTechnical, res.hnEconomics);
        res.hcmTotal = aggregateFaculty(res.hcmTechnical, res.hcmEconomics);
        res.allTechnical = aggregateFaculty(res.hnTechnical, res.hcmTechnical);
        res.allEconomics = aggregateFaculty(res.hnEconomics, res.hcmEconomics);
        res.allTotal = aggregateFaculty(res.allTechnical, res.allEconomics);

        checkSanityWarnings(res);

        res.calcNote = String.format(
            "[Tự động tổng hợp %d đợt (Đợt 1 + Đợt 2)]: Toàn học viện tốt nghiệp: %,d / %,d SV cuối khóa (Khối Kỹ thuật: %,d/%,d = %.2f%%, Khối Kinh tế: %,d/%,d = %.2f%%) → Tỷ lệ tốt nghiệp đúng hạn T1.03: %.2f%%.",
            batches.size(),
            res.allTotal.graduatedStudents, res.allTotal.finalStudents,
            res.allTechnical.graduatedStudents, res.allTechnical.finalStudents, res.allTechnical.rateByFinal,
            res.allEconomics.graduatedStudents, res.allEconomics.finalStudents, res.allEconomics.rateByFinal,
            res.allTotal.rateByFinal
        );

        return res;
    }

    private static FacultyGroupStats combineCampusFaculty(
            List<BatchSnapshot> batches, String campus, String facultyGroup, List<MajorRow> combinedMajors) {

        int directInitial = 0;
        int directFinal = 0;
        int directEligible = 0;
        int directGraduated = 0;

        for (BatchSnapshot b : batches) {
            FacultyGroupStats s = getCell(b, campus, facultyGroup);
            if (s == null) continue;
            directInitial = Math.max(directInitial, s.initialStudents);
            directFinal = Math.max(directFinal, s.finalStudents);
            directEligible += s.eligibleStudents;
            directGraduated += s.graduatedStudents;
        }

        int majorsInitial = 0;
        int majorsFinal = 0;
        int majorsEligible = 0;
        int majorsGraduated = 0;
        boolean hasMajors = false;
        for (MajorRow m : combinedMajors) {
            if (campus.equalsIgnoreCase(m.campus) && facultyGroup.equalsIgnoreCase(m.facultyGroup)) {
                hasMajors = true;
                majorsInitial += m.initialStudents;
                majorsFinal += m.finalStudents;
                majorsEligible += m.eligibleStudents;
                majorsGraduated += m.graduatedStudents;
            }
        }

        FacultyGroupStats combined = new FacultyGroupStats();
        combined.initialStudents = hasMajors ? Math.max(directInitial, majorsInitial) : directInitial;
        combined.finalStudents = hasMajors ? Math.max(directFinal, majorsFinal) : directFinal;
        combined.eligibleStudents = (directEligible == 0 && hasMajors) ? majorsEligible : directEligible;
        combined.graduatedStudents = (directGraduated == 0 && hasMajors) ? majorsGraduated : directGraduated;

        recomputeFacultyRates(combined);
        return combined;
    }

    private static FacultyGroupStats getCell(BatchSnapshot b, String campus, String facultyGroup) {
        if ("HN".equalsIgnoreCase(campus)) {
            return "KY_THUAT".equalsIgnoreCase(facultyGroup) ? b.hnTechnical : b.hnEconomics;
        }
        if ("HCM".equalsIgnoreCase(campus)) {
            return "KY_THUAT".equalsIgnoreCase(facultyGroup) ? b.hcmTechnical : b.hcmEconomics;
        }
        return null;
    }

    private static void checkSanityWarnings(CombinedResult res) {
        checkCellWarning(res.warnings, "HN – Khối Kỹ thuật", res.hnTechnical);
        checkCellWarning(res.warnings, "HN – Khối Kinh tế & TT", res.hnEconomics);
        checkCellWarning(res.warnings, "HCM – Khối Kỹ thuật", res.hcmTechnical);
        checkCellWarning(res.warnings, "HCM – Khối Kinh tế & TT", res.hcmEconomics);
        for (MajorRow m : res.majors) {
            if (m.finalStudents > 0 && m.graduatedStudents > m.finalStudents) {
                String label = (m.majorName != null && !m.majorName.isEmpty() && !m.majorName.equalsIgnoreCase(m.majorCode))
                        ? (m.majorCode + " – " + m.majorName)
                        : m.majorCode;
                res.warnings.add(String.format(
                    "Ngành %s (%s): Tổng SV tốt nghiệp cộng dồn (%,d) vượt quá SV cuối khóa (%,d) — vui lòng kiểm tra Đợt 2 chỉ nhập số SV bổ sung, không nhập cộng dồn Đợt 1.",
                    label, m.campus, m.graduatedStudents, m.finalStudents
                ));
            }
        }
    }

    private static void checkCellWarning(List<String> warnings, String label, FacultyGroupStats stats) {
        if (stats == null) return;
        if (stats.finalStudents > 0 && stats.graduatedStudents > stats.finalStudents) {
            warnings.add(String.format(
                "%s: Tổng SV tốt nghiệp cộng dồn (%,d) vượt quá SV cuối khóa (%,d) — vui lòng kiểm tra Đợt 2 chỉ nhập số SV bổ sung, không nhập cộng dồn Đợt 1.",
                label, stats.graduatedStudents, stats.finalStudents
            ));
        }
    }

    // -------------------------------------------------------------------------
    // Sheet Parsing (Auto-detect New Vertical Format vs Legacy Horizontal Format)
    // -------------------------------------------------------------------------
    static SheetData parseSheet(Sheet sheet, FormulaEvaluator evaluator, String campus) {
        VerticalHeaderSpec verticalSpec = detectVerticalHeader(sheet);
        if (verticalSpec != null) {
            return parseVerticalSheet(sheet, evaluator, campus, verticalSpec);
        }
        return parseLegacyHorizontalSheet(sheet, evaluator, campus);
    }

    private static VerticalHeaderSpec detectVerticalHeader(Sheet sheet) {
        int maxScan = Math.min(sheet.getLastRowNum(), 12);
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            VerticalHeaderSpec spec = new VerticalHeaderSpec();
            spec.headerRowIdx = r;
            int lastCol = Math.min(row.getLastCellNum(), 25);
            for (int c = 0; c < lastCol; c++) {
                String val = normalizeText(getCellString(row, c));
                if (val.isEmpty()) continue;

                if (spec.codeCol == -1 && (val.contains("ma nganh") || val.contains("ma ct") || val.contains("ma don vi") || val.equals("ma"))) {
                    spec.codeCol = c;
                } else if (spec.nameCol == -1 && (val.contains("ten nganh") || val.contains("nganh dao tao") || val.contains("chuong trinh") || val.contains("ten khoa") || val.contains("don vi"))) {
                    spec.nameCol = c;
                } else if (spec.groupCol == -1 && (val.contains("khoi nganh") || val.equals("khoi"))) {
                    spec.groupCol = c;
                } else if (spec.initialCol == -1 && val.contains("dau khoa")) {
                    spec.initialCol = c;
                } else if (spec.finalCol == -1 && (val.contains("cuoi khoa") || val.contains("khoa hoc") || val.contains("tong sv") || val.contains("tong sinh vien"))) {
                    spec.finalCol = c;
                } else if (spec.eligibleCol == -1 && (val.contains("du dk") || val.contains("du dieu kien"))) {
                    spec.eligibleCol = c;
                } else if (spec.graduatedCol == -1 && val.contains("tot nghiep") && !val.contains("du dk") && !val.contains("du dieu kien") && !val.contains("moc")) {
                    spec.graduatedCol = c;
                }
            }
            // A valid vertical header has at least 2 distinct student-count metric columns on the same row
            int metricCols = (spec.initialCol >= 0 ? 1 : 0)
                    + (spec.finalCol >= 0 ? 1 : 0)
                    + (spec.eligibleCol >= 0 ? 1 : 0)
                    + (spec.graduatedCol >= 0 ? 1 : 0);
            if (metricCols >= 2 && spec.finalCol >= 0 && spec.graduatedCol >= 0) {
                return spec;
            }
        }
        return null;
    }

    private static SheetData parseVerticalSheet(
            Sheet sheet, FormulaEvaluator evaluator, String campus, VerticalHeaderSpec spec) {

        SheetData sd = new SheetData(campus);

        // Scan metadata rows above header for Khóa & Mốc xét TN
        for (int r = 0; r < spec.headerRowIdx; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int lastCol = Math.min(row.getLastCellNum(), 12);
            for (int c = 0; c < lastCol; c++) {
                String raw = getCellString(row, c).trim();
                String norm = normalizeText(raw);
                if (norm.isEmpty()) continue;

                if (sd.detectedCohort == null && norm.startsWith("khoa dao tao")) {
                    // Check next non-empty cell(s) on the right (handles merged label A3:B3 -> value in C3)
                    String nextVal = findNextCellString(row, c + 1, Math.min(c + 3, lastCol));
                    if (!nextVal.isEmpty()) sd.detectedCohort = nextVal;
                } else if (sd.detectedCohort == null) {
                    Matcher cM = Pattern.compile("KHÓA\\s*(\\d{4})", Pattern.CASE_INSENSITIVE).matcher(raw);
                    if (cM.find()) sd.detectedCohort = "Khóa " + cM.group(1);
                }

                if (sd.detectedMilestone == null && norm.startsWith("moc xet")) {
                    String nextVal = findNextCellString(row, c + 1, Math.min(c + 2, lastCol));
                    if (!nextVal.isEmpty()) sd.detectedMilestone = nextVal;
                }
            }
        }

        // Parse each data row below the header
        int lastRow = sheet.getLastRowNum();
        for (int r = spec.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String rawCode = spec.codeCol >= 0 ? getCellString(row, spec.codeCol).trim() : "";
            String rawName = spec.nameCol >= 0 ? getCellString(row, spec.nameCol).trim() : "";
            String rawGroup = spec.groupCol >= 0 ? getCellString(row, spec.groupCol).trim() : "";

            // Skip summary/total footer rows if user manually added one
            String normCode = normalizeText(rawCode);
            String normName = normalizeText(rawName);
            if (normCode.startsWith("tong") || normCode.startsWith("cong") || normCode.equals("total")
                    || normName.startsWith("tong cong") || normName.startsWith("tong so") || normName.equals("tong") || normName.equals("total")) {
                continue;
            }

            int initVal = spec.initialCol >= 0 ? getCellInt(row, spec.initialCol, evaluator) : 0;
            int finVal = spec.finalCol >= 0 ? getCellInt(row, spec.finalCol, evaluator) : 0;
            int eligVal = spec.eligibleCol >= 0 ? getCellInt(row, spec.eligibleCol, evaluator) : 0;
            int gradVal = spec.graduatedCol >= 0 ? getCellInt(row, spec.graduatedCol, evaluator) : 0;

            if (initVal == 0 && finVal == 0 && eligVal == 0 && gradVal == 0) {
                continue;
            }
            if (rawCode.isEmpty() && rawName.isEmpty()) {
                continue;
            }

            String majorCode = !rawCode.isEmpty() ? rawCode : truncate(rawName, 50);
            String majorName = !rawName.isEmpty() ? rawName : resolveMajorName(majorCode);
            String facultyGroup = parseFacultyGroupLabel(rawGroup, majorCode, majorName);

            MajorRow mr = new MajorRow();
            mr.campus = campus;
            mr.facultyGroup = facultyGroup;
            mr.majorCode = majorCode;
            mr.majorName = majorName;
            mr.initialStudents = initVal;
            mr.finalStudents = finVal;
            mr.eligibleStudents = eligVal;
            mr.graduatedStudents = gradVal;
            recomputeMajorRates(mr);
            sd.majors.add(mr);

            FacultyGroupStats bucket = "KINH_TE".equals(facultyGroup) ? sd.economics : sd.technical;
            bucket.initialStudents += initVal;
            bucket.finalStudents += finVal;
            bucket.eligibleStudents += eligVal;
            bucket.graduatedStudents += gradVal;
        }

        recomputeFacultyRates(sd.technical);
        recomputeFacultyRates(sd.economics);
        return sd;
    }

    private static SheetData parseLegacyHorizontalSheet(Sheet sheet, FormulaEvaluator evaluator, String campus) {
        SheetData sd = new SheetData(campus);

        String t1 = getCellString(sheet.getRow(0), 0) + " " + getCellString(sheet.getRow(1), 0);
        Matcher cM = Pattern.compile("KHÓA\\s*(\\d{4})", Pattern.CASE_INSENSITIVE).matcher(t1);
        if (cM.find()) sd.detectedCohort = "Khóa " + cM.group(1);

        String r9Title = getCellString(sheet.getRow(8), 1);
        if (sd.detectedCohort == null) {
            Matcher r9Cohort = Pattern.compile("(?:tốt nghiệp|khóa)\\s*(20\\d{2})", Pattern.CASE_INSENSITIVE).matcher(r9Title);
            if (r9Cohort.find()) sd.detectedCohort = "Khóa " + r9Cohort.group(1);
        }
        Matcher mM = Pattern.compile("\\((T\\d{1,2}\\.\\d{4})\\)", Pattern.CASE_INSENSITIVE).matcher(r9Title);
        if (mM.find()) sd.detectedMilestone = mM.group(1);

        int techCol = -1;
        int econCol = -1;

        for (int r = 1; r <= 4; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = getCellString(row, c).trim().toLowerCase(Locale.ROOT);
                if (techCol == -1 && (val.contains("khối kỹ thuật") || (val.contains("kỹ thuật") && val.contains("tổng")))) {
                    techCol = c;
                }
                if (econCol == -1 && (val.contains("kinh tế") || val.contains("kinh tế và truyền thông"))) {
                    econCol = c;
                }
            }
        }

        if (techCol == -1) techCol = "HN".equalsIgnoreCase(campus) ? 14 : 16;
        if (econCol == -1) econCol = "HN".equalsIgnoreCase(campus) ? 16 : 18;

        Row r6 = sheet.getRow(5);
        Row r7 = sheet.getRow(6);
        Row r8 = sheet.getRow(7);
        Row r9 = sheet.getRow(8);

        sd.technical.initialStudents = getCellInt(r6, techCol, evaluator);
        sd.technical.finalStudents = getCellInt(r7, techCol, evaluator);
        sd.technical.eligibleStudents = getCellInt(r8, techCol, evaluator);
        sd.technical.graduatedStudents = getCellInt(r9, techCol, evaluator);
        recomputeFacultyRates(sd.technical);

        sd.economics.initialStudents = getCellInt(r6, econCol, evaluator);
        sd.economics.finalStudents = getCellInt(r7, econCol, evaluator);
        sd.economics.eligibleStudents = getCellInt(r8, econCol, evaluator);
        sd.economics.graduatedStudents = getCellInt(r9, econCol, evaluator);
        recomputeFacultyRates(sd.economics);

        Row majorHeaderRow = sheet.getRow(3);
        if (majorHeaderRow != null) {
            for (int c = 2; c < techCol; c += 2) {
                String majorCode = getCellString(majorHeaderRow, c).trim();
                if (majorCode.isEmpty() || majorCode.equalsIgnoreCase("sl") || majorCode.equalsIgnoreCase("tt")) {
                    continue;
                }
                MajorRow mr = new MajorRow();
                mr.campus = campus;
                mr.facultyGroup = "KY_THUAT";
                mr.majorCode = majorCode;
                mr.majorName = resolveMajorName(majorCode);
                mr.initialStudents = getCellInt(r6, c, evaluator);
                mr.finalStudents = getCellInt(r7, c, evaluator);
                mr.eligibleStudents = getCellInt(r8, c, evaluator);
                mr.graduatedStudents = getCellInt(r9, c, evaluator);
                recomputeMajorRates(mr);
                sd.majors.add(mr);
            }
        }

        return sd;
    }

    private static String findNextCellString(Row row, int startCol, int endColInclusive) {
        for (int c = startCol; c <= endColInclusive; c++) {
            String s = getCellString(row, c).trim();
            if (!s.isEmpty()) return s;
        }
        return "";
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    // -------------------------------------------------------------------------
    // Helper Classes & Styles
    // -------------------------------------------------------------------------
    static class ProgramItem {
        final String code;
        final String name;
        final String facultyGroup;

        ProgramItem(String code, String name, String facultyGroup) {
            this.code = code;
            this.name = name;
            this.facultyGroup = facultyGroup;
        }
    }

    private static class VerticalHeaderSpec {
        int headerRowIdx = -1;
        int codeCol = -1;
        int nameCol = -1;
        int groupCol = -1;
        int initialCol = -1;
        int finalCol = -1;
        int eligibleCol = -1;
        int graduatedCol = -1;
    }

    static class FacultyGroupStats {
        int initialStudents = 0;
        int finalStudents = 0;
        int eligibleStudents = 0;
        int graduatedStudents = 0;
        double rateByFinal = 0.0;
        double rateByInitial = 0.0;

        FacultyGroupStats() {}

        FacultyGroupStats(int initialStudents, int finalStudents, int eligibleStudents, int graduatedStudents) {
            this.initialStudents = initialStudents;
            this.finalStudents = finalStudents;
            this.eligibleStudents = eligibleStudents;
            this.graduatedStudents = graduatedStudents;
            recomputeFacultyRates(this);
        }
    }

    static class MajorRow {
        String campus;
        String facultyGroup;
        String majorCode;
        String majorName;
        int initialStudents = 0;
        int finalStudents = 0;
        int eligibleStudents = 0;
        int graduatedStudents = 0;
        double rateByFinal = 0.0;
        double rateByInitial = 0.0;

        boolean isAllZero() {
            return initialStudents == 0 && finalStudents == 0 && eligibleStudents == 0 && graduatedStudents == 0;
        }
    }

    static class BatchSnapshot {
        String batchCode;
        String batchLabel;
        String fileName;
        String uploadedAt;
        Integer uploadedBy;
        String cohort;
        String milestone;
        boolean hasCampusRows = false;
        FacultyGroupStats hnTechnical = new FacultyGroupStats();
        FacultyGroupStats hnEconomics = new FacultyGroupStats();
        FacultyGroupStats hnTotal;
        FacultyGroupStats hcmTechnical = new FacultyGroupStats();
        FacultyGroupStats hcmEconomics = new FacultyGroupStats();
        FacultyGroupStats hcmTotal;
        FacultyGroupStats allTechnical;
        FacultyGroupStats allEconomics;
        FacultyGroupStats allTotal;
        List<MajorRow> majors = new ArrayList<>();

        BatchSnapshot(String batchCode) {
            this.batchCode = batchCode;
        }
    }

    static class CombinedResult {
        String cohort = "Khóa 2021";
        String milestone = "";
        String calcNote = "";
        FacultyGroupStats hnTechnical = new FacultyGroupStats();
        FacultyGroupStats hnEconomics = new FacultyGroupStats();
        FacultyGroupStats hnTotal = new FacultyGroupStats();
        FacultyGroupStats hcmTechnical = new FacultyGroupStats();
        FacultyGroupStats hcmEconomics = new FacultyGroupStats();
        FacultyGroupStats hcmTotal = new FacultyGroupStats();
        FacultyGroupStats allTechnical = new FacultyGroupStats();
        FacultyGroupStats allEconomics = new FacultyGroupStats();
        FacultyGroupStats allTotal = new FacultyGroupStats();
        List<MajorRow> majors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
    }

    static class SheetData {
        String campus;
        String detectedCohort;
        String detectedMilestone;
        FacultyGroupStats technical = new FacultyGroupStats();
        FacultyGroupStats economics = new FacultyGroupStats();
        List<MajorRow> majors = new ArrayList<>();

        SheetData(String campus) {
            this.campus = campus;
        }
    }

    private static class SummaryRowToInsert {
        String periodCode;
        String cohort;
        String milestone;
        String campus;
        String facultyGroup;
        FacultyGroupStats stats;

        SummaryRowToInsert(String periodCode, String cohort, String milestone, String campus, String facultyGroup, FacultyGroupStats stats) {
            this.periodCode = periodCode;
            this.cohort = cohort;
            this.milestone = milestone;
            this.campus = campus;
            this.facultyGroup = facultyGroup;
            this.stats = stats;
        }
    }

    private static class TemplateStyles {
        final XSSFCellStyle orgTitle;
        final XSSFCellStyle sheetTitle;
        final XSSFCellStyle metaLabel;
        final XSSFCellStyle metaInput;
        final XSSFCellStyle metaHint;
        final XSSFCellStyle headerMain;
        final XSSFCellStyle headerNumeric;
        final XSSFCellStyle lockedCenter;
        final XSSFCellStyle lockedCenterBold;
        final XSSFCellStyle lockedLeft;
        final XSSFCellStyle groupTech;
        final XSSFCellStyle groupEcon;
        final XSSFCellStyle editableInt;
        final XSSFCellStyle editableText;
        final XSSFCellStyle editableCenter;
        final XSSFCellStyle guideSection;
        final XSSFCellStyle guideImportant;
        final XSSFCellStyle guideNormal;

        TemplateStyles(XSSFWorkbook wb) {
            DataFormat fmt = wb.createDataFormat();
            short intFmt = fmt.getFormat("#,##0");

            XSSFFont fOrg = wb.createFont();
            fOrg.setFontName("Calibri");
            fOrg.setFontHeightInPoints((short) 11);
            fOrg.setBold(true);
            fOrg.setColor(new XSSFColor(new byte[]{(byte) 51, (byte) 65, (byte) 85}, null));
            orgTitle = wb.createCellStyle();
            orgTitle.setFont(fOrg);
            orgTitle.setAlignment(HorizontalAlignment.CENTER);
            orgTitle.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFFont fTitle = wb.createFont();
            fTitle.setFontName("Calibri");
            fTitle.setFontHeightInPoints((short) 13);
            fTitle.setBold(true);
            fTitle.setColor(new XSSFColor(new byte[]{(byte) 30, (byte) 58, (byte) 138}, null));
            sheetTitle = wb.createCellStyle();
            sheetTitle.setFont(fTitle);
            sheetTitle.setAlignment(HorizontalAlignment.CENTER);
            sheetTitle.setVerticalAlignment(VerticalAlignment.CENTER);
            sheetTitle.setWrapText(true);

            XSSFFont fMetaLbl = wb.createFont();
            fMetaLbl.setFontName("Calibri");
            fMetaLbl.setFontHeightInPoints((short) 10);
            fMetaLbl.setBold(true);
            fMetaLbl.setColor(new XSSFColor(new byte[]{(byte) 30, (byte) 41, (byte) 59}, null));
            metaLabel = wb.createCellStyle();
            metaLabel.setFont(fMetaLbl);
            metaLabel.setAlignment(HorizontalAlignment.RIGHT);
            metaLabel.setVerticalAlignment(VerticalAlignment.CENTER);

            metaInput = wb.createCellStyle();
            metaInput.setFont(fMetaLbl);
            metaInput.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 254, (byte) 252, (byte) 232}, null));
            metaInput.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            applyThinBorders(metaInput);
            metaInput.setAlignment(HorizontalAlignment.CENTER);
            metaInput.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFFont fHint = wb.createFont();
            fHint.setFontName("Calibri");
            fHint.setFontHeightInPoints((short) 10);
            fHint.setItalic(true);
            fHint.setColor(new XSSFColor(new byte[]{(byte) 21, (byte) 128, (byte) 61}, null));
            metaHint = wb.createCellStyle();
            metaHint.setFont(fHint);
            metaHint.setAlignment(HorizontalAlignment.LEFT);
            metaHint.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFFont fHeader = wb.createFont();
            fHeader.setFontName("Calibri");
            fHeader.setFontHeightInPoints((short) 10);
            fHeader.setBold(true);
            fHeader.setColor(IndexedColors.WHITE.getIndex());

            headerMain = wb.createCellStyle();
            headerMain.setFont(fHeader);
            headerMain.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 30, (byte) 58, (byte) 138}, null));
            headerMain.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerMain.setAlignment(HorizontalAlignment.CENTER);
            headerMain.setVerticalAlignment(VerticalAlignment.CENTER);
            headerMain.setWrapText(true);
            applyThinBorders(headerMain);

            headerNumeric = wb.createCellStyle();
            headerNumeric.setFont(fHeader);
            headerNumeric.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 21, (byte) 128, (byte) 61}, null));
            headerNumeric.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerNumeric.setAlignment(HorizontalAlignment.CENTER);
            headerNumeric.setVerticalAlignment(VerticalAlignment.CENTER);
            headerNumeric.setWrapText(true);
            applyThinBorders(headerNumeric);

            XSSFFont fBody = wb.createFont();
            fBody.setFontName("Calibri");
            fBody.setFontHeightInPoints((short) 10);

            XSSFFont fBodyBold = wb.createFont();
            fBodyBold.setFontName("Calibri");
            fBodyBold.setFontHeightInPoints((short) 10);
            fBodyBold.setBold(true);

            XSSFColor lightSlate = new XSSFColor(new byte[]{(byte) 248, (byte) 250, (byte) 252}, null);

            lockedCenter = wb.createCellStyle();
            lockedCenter.setFont(fBody);
            lockedCenter.setFillForegroundColor(lightSlate);
            lockedCenter.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            lockedCenter.setAlignment(HorizontalAlignment.CENTER);
            lockedCenter.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(lockedCenter);

            lockedCenterBold = wb.createCellStyle();
            lockedCenterBold.setFont(fBodyBold);
            lockedCenterBold.setFillForegroundColor(lightSlate);
            lockedCenterBold.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            lockedCenterBold.setAlignment(HorizontalAlignment.CENTER);
            lockedCenterBold.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(lockedCenterBold);

            lockedLeft = wb.createCellStyle();
            lockedLeft.setFont(fBody);
            lockedLeft.setFillForegroundColor(lightSlate);
            lockedLeft.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            lockedLeft.setAlignment(HorizontalAlignment.LEFT);
            lockedLeft.setVerticalAlignment(VerticalAlignment.CENTER);
            lockedLeft.setWrapText(true);
            applyThinBorders(lockedLeft);

            XSSFFont fTech = wb.createFont();
            fTech.setFontName("Calibri");
            fTech.setFontHeightInPoints((short) 10);
            fTech.setBold(true);
            fTech.setColor(new XSSFColor(new byte[]{(byte) 29, (byte) 78, (byte) 216}, null));
            groupTech = wb.createCellStyle();
            groupTech.setFont(fTech);
            groupTech.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 239, (byte) 246, (byte) 255}, null));
            groupTech.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            groupTech.setAlignment(HorizontalAlignment.CENTER);
            groupTech.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(groupTech);

            XSSFFont fEcon = wb.createFont();
            fEcon.setFontName("Calibri");
            fEcon.setFontHeightInPoints((short) 10);
            fEcon.setBold(true);
            fEcon.setColor(new XSSFColor(new byte[]{(byte) 67, (byte) 56, (byte) 202}, null));
            groupEcon = wb.createCellStyle();
            groupEcon.setFont(fEcon);
            groupEcon.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 238, (byte) 242, (byte) 255}, null));
            groupEcon.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            groupEcon.setAlignment(HorizontalAlignment.CENTER);
            groupEcon.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(groupEcon);

            editableInt = wb.createCellStyle();
            editableInt.setFont(fBody);
            editableInt.setDataFormat(intFmt);
            editableInt.setAlignment(HorizontalAlignment.RIGHT);
            editableInt.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(editableInt);

            editableText = wb.createCellStyle();
            editableText.setFont(fBody);
            editableText.setAlignment(HorizontalAlignment.LEFT);
            editableText.setVerticalAlignment(VerticalAlignment.CENTER);
            editableText.setWrapText(true);
            applyThinBorders(editableText);

            editableCenter = wb.createCellStyle();
            editableCenter.setFont(fBody);
            editableCenter.setAlignment(HorizontalAlignment.CENTER);
            editableCenter.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(editableCenter);

            XSSFFont fSec = wb.createFont();
            fSec.setFontName("Calibri");
            fSec.setFontHeightInPoints((short) 11);
            fSec.setBold(true);
            fSec.setColor(new XSSFColor(new byte[]{(byte) 15, (byte) 23, (byte) 42}, null));
            guideSection = wb.createCellStyle();
            guideSection.setFont(fSec);
            guideSection.setWrapText(true);
            guideSection.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFFont fImp = wb.createFont();
            fImp.setFontName("Calibri");
            fImp.setFontHeightInPoints((short) 10);
            fImp.setBold(true);
            fImp.setColor(new XSSFColor(new byte[]{(byte) 21, (byte) 128, (byte) 61}, null));
            guideImportant = wb.createCellStyle();
            guideImportant.setFont(fImp);
            guideImportant.setWrapText(true);
            guideImportant.setVerticalAlignment(VerticalAlignment.CENTER);

            guideNormal = wb.createCellStyle();
            guideNormal.setFont(fBody);
            guideNormal.setWrapText(true);
            guideNormal.setVerticalAlignment(VerticalAlignment.CENTER);
        }

        private static void applyThinBorders(XSSFCellStyle style) {
            style.setBorderTop(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
        }
    }

    private static void recomputeFacultyRates(FacultyGroupStats f) {
        if (f == null) return;
        f.rateByFinal = f.finalStudents > 0 ? round2(f.graduatedStudents * 100.0 / f.finalStudents) : 0.0;
        f.rateByInitial = f.initialStudents > 0 ? round2(f.graduatedStudents * 100.0 / f.initialStudents) : 0.0;
    }

    private static void recomputeMajorRates(MajorRow m) {
        if (m == null) return;
        m.rateByFinal = m.finalStudents > 0 ? round2(m.graduatedStudents * 100.0 / m.finalStudents) : 0.0;
        m.rateByInitial = m.initialStudents > 0 ? round2(m.graduatedStudents * 100.0 / m.initialStudents) : 0.0;
    }

    private static FacultyGroupStats copyStats(FacultyGroupStats src) {
        if (src == null) return new FacultyGroupStats();
        FacultyGroupStats c = new FacultyGroupStats();
        c.initialStudents = src.initialStudents;
        c.finalStudents = src.finalStudents;
        c.eligibleStudents = src.eligibleStudents;
        c.graduatedStudents = src.graduatedStudents;
        c.rateByFinal = src.rateByFinal;
        c.rateByInitial = src.rateByInitial;
        return c;
    }

    private static FacultyGroupStats aggregateFaculty(FacultyGroupStats a, FacultyGroupStats b) {
        FacultyGroupStats agg = new FacultyGroupStats();
        agg.initialStudents = (a != null ? a.initialStudents : 0) + (b != null ? b.initialStudents : 0);
        agg.finalStudents = (a != null ? a.finalStudents : 0) + (b != null ? b.finalStudents : 0);
        agg.eligibleStudents = (a != null ? a.eligibleStudents : 0) + (b != null ? b.eligibleStudents : 0);
        agg.graduatedStudents = (a != null ? a.graduatedStudents : 0) + (b != null ? b.graduatedStudents : 0);
        recomputeFacultyRates(agg);
        return agg;
    }

    private static FacultyGroupStats rowToStats(Map<String, Object> r) {
        FacultyGroupStats f = new FacultyGroupStats();
        f.initialStudents = toInt(r.get("initial_students"));
        f.finalStudents = toInt(r.get("final_students"));
        f.eligibleStudents = toInt(r.get("eligible_students"));
        f.graduatedStudents = toInt(r.get("graduated_students"));
        f.rateByFinal = toDouble(r.get("graduation_rate_by_final"));
        f.rateByInitial = toDouble(r.get("graduation_rate_by_initial"));
        return f;
    }

    private static int toInt(Object val) {
        if (val instanceof Number) return ((Number) val).intValue();
        if (val == null) return 0;
        try { return Integer.parseInt(String.valueOf(val).trim()); } catch (Exception e) { return 0; }
    }

    private static double toDouble(Object val) {
        if (val instanceof Number) return ((Number) val).doubleValue();
        if (val == null) return 0.0;
        try { return Double.parseDouble(String.valueOf(val).trim()); } catch (Exception e) { return 0.0; }
    }

    private Sheet findSheet(Workbook wb, String... names) {
        for (String n : names) {
            Sheet s = wb.getSheet(n);
            if (s != null) return s;
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i);
            for (String n : names) {
                if (name.equalsIgnoreCase(n) || name.contains(n)) {
                    return wb.getSheetAt(i);
                }
            }
        }
        return null;
    }

    private static String getCellString(Row row, int col) {
        if (row == null || col < 0) return "";
        Cell cell = row.getCell(col);
        if (cell == null) return "";
        try {
            switch (cell.getCellType()) {
                case STRING: return cell.getStringCellValue();
                case NUMERIC: return String.valueOf((long) cell.getNumericCellValue());
                case FORMULA: return cell.getCellFormula();
                default: return "";
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static int getCellInt(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return 0;
        Cell cell = row.getCell(col);
        if (cell == null) return 0;
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null) {
                    if (cv.getCellType() == CellType.NUMERIC) return (int) Math.round(cv.getNumberValue());
                    if (cv.getCellType() == CellType.STRING) return parseSafeInt(cv.getStringValue());
                }
            } else if (type == CellType.NUMERIC) {
                return (int) Math.round(cell.getNumericCellValue());
            } else if (type == CellType.STRING) {
                return parseSafeInt(cell.getStringCellValue());
            }
        } catch (Exception e) {
            try {
                return (int) Math.round(cell.getNumericCellValue());
            } catch (Exception ignore) {}
        }
        return 0;
    }

    private static int parseSafeInt(String s) {
        if (s == null) return 0;
        String clean = s.replaceAll("[^0-9]", "");
        if (clean.isEmpty()) return 0;
        try {
            return Integer.parseInt(clean);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String resolveMajorName(String code) {
        if (code == null) return "";
        String c = code.trim().toUpperCase(Locale.ROOT);
        if (c.equals("ĐTVT") || c.equals("DTVT")) return "Kỹ thuật Điện tử Viễn thông";
        if (c.equals("Đ-ĐT") || c.equals("D-DT") || c.equals("DDT")) return "Kỹ thuật Điện, Điện tử";
        if (c.equals("CNTT")) return "Công nghệ Thông tin";
        if (c.equals("CN ĐPT") || c.equals("CNDPT")) return "Công nghệ Đa phương tiện";
        if (c.equals("ATTT")) return "An toàn Thông tin";
        if (c.equals("CNTT-CLC")) return "Công nghệ Thông tin (Chất lượng cao)";
        if (c.equals("KT ĐKTĐH") || c.equals("KTDKTDH")) return "Kỹ thuật Điều khiển & Tự động hóa";
        return code;
    }

    private JSONObject batchSnapshotToJson(BatchSnapshot b) {
        FacultyGroupStats hnTot = b.hnTotal != null ? b.hnTotal : aggregateFaculty(b.hnTechnical, b.hnEconomics);
        FacultyGroupStats hcmTot = b.hcmTotal != null ? b.hcmTotal : aggregateFaculty(b.hcmTechnical, b.hcmEconomics);
        FacultyGroupStats allTech = b.allTechnical != null ? b.allTechnical : aggregateFaculty(b.hnTechnical, b.hcmTechnical);
        FacultyGroupStats allEcon = b.allEconomics != null ? b.allEconomics : aggregateFaculty(b.hnEconomics, b.hcmEconomics);
        FacultyGroupStats allTot = b.allTotal != null ? b.allTotal : aggregateFaculty(allTech, allEcon);

        JSONObject obj = new JSONObject();
        obj.put("batch_code", b.batchCode);
        obj.put("batch_label", b.batchLabel != null ? b.batchLabel : defaultBatchLabel(b.batchCode));
        obj.put("file_name", b.fileName != null ? b.fileName : JSONObject.NULL);
        obj.put("uploaded_at", b.uploadedAt != null ? b.uploadedAt : JSONObject.NULL);
        obj.put("uploaded_by", b.uploadedBy != null ? b.uploadedBy : JSONObject.NULL);
        obj.put("cohort", b.cohort != null ? b.cohort : "");
        obj.put("milestone", b.milestone != null ? b.milestone : "");
        obj.put("ratio", allTot.rateByFinal);
        obj.put("ratio_by_initial", allTot.rateByInitial);
        obj.put("summary", buildSummaryJson(allTot, allTech, allEcon));
        obj.put("campus_breakdown", buildCampusJson(
            b.hnTechnical, b.hnEconomics, hnTot,
            b.hcmTechnical, b.hcmEconomics, hcmTot
        ));
        obj.put("majors", majorsToJsonArray(b.majors));
        return obj;
    }

    private JSONObject buildSummaryJson(FacultyGroupStats all, FacultyGroupStats tech, FacultyGroupStats econ) {
        JSONObject summaryJson = new JSONObject();
        summaryJson.put("all", facultyToJson(all));
        summaryJson.put("technical", facultyToJson(tech));
        summaryJson.put("economics", facultyToJson(econ));
        return summaryJson;
    }

    private JSONObject buildCampusJson(
            FacultyGroupStats hnTech, FacultyGroupStats hnEcon, FacultyGroupStats hnTot,
            FacultyGroupStats hcmTech, FacultyGroupStats hcmEcon, FacultyGroupStats hcmTot) {
        JSONObject campusJson = new JSONObject();
        JSONObject hnJson = new JSONObject();
        hnJson.put("technical", facultyToJson(hnTech));
        hnJson.put("economics", facultyToJson(hnEcon));
        hnJson.put("total", facultyToJson(hnTot));
        campusJson.put("hn", hnJson);

        JSONObject hcmJson = new JSONObject();
        hcmJson.put("technical", facultyToJson(hcmTech));
        hcmJson.put("economics", facultyToJson(hcmEcon));
        hcmJson.put("total", facultyToJson(hcmTot));
        campusJson.put("hcm", hcmJson);
        return campusJson;
    }

    private JSONArray majorsToJsonArray(List<MajorRow> majors) {
        JSONArray majorsArr = new JSONArray();
        for (MajorRow m : majors) {
            JSONObject mo = new JSONObject();
            mo.put("campus", m.campus);
            mo.put("facultyGroup", m.facultyGroup);
            mo.put("majorCode", m.majorCode);
            mo.put("majorName", m.majorName);
            mo.put("initialStudents", m.initialStudents);
            mo.put("finalStudents", m.finalStudents);
            mo.put("eligibleStudents", m.eligibleStudents);
            mo.put("graduatedStudents", m.graduatedStudents);
            mo.put("rateByFinal", m.rateByFinal);
            mo.put("rateByInitial", m.rateByInitial);
            majorsArr.put(mo);
        }
        return majorsArr;
    }

    private JSONObject facultyToJson(FacultyGroupStats f) {
        JSONObject obj = new JSONObject();
        obj.put("initialStudents", f != null ? f.initialStudents : 0);
        obj.put("finalStudents", f != null ? f.finalStudents : 0);
        obj.put("eligibleStudents", f != null ? f.eligibleStudents : 0);
        obj.put("graduatedStudents", f != null ? f.graduatedStudents : 0);
        obj.put("rateByFinal", f != null ? f.rateByFinal : 0.0);
        obj.put("rateByInitial", f != null ? f.rateByInitial : 0.0);
        return obj;
    }
}
