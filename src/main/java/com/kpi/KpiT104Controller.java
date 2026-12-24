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
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT104Controller - REST endpoints for KPI T1.04
 * "Tỷ lệ sinh viên học vượt tiến độ"
 * Công thức KPI: SV hoàn thành CTĐT sớm / Tổng SV khóa học × 100%
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 *
 * Biểu mẫu Excel động (từ dbo.training_programs hệ Đại học, mã 7xxxxxx):
 *   - 2 sheet: HN (Cơ sở Hà Nội) và HCM (Cơ sở TP.HCM) + sheet Huongdan
 *   - 6 cột: TT | Mã ngành / CTĐT | Tên ngành / CTĐT | Khối ngành | Tổng SV khóa học | Số SV hoàn thành CTĐT sớm
 *   - Chỉ nhập số nguyên — không có cột tỷ lệ (%) hay công thức Excel.
 *   - Hỗ trợ nhập 2 đợt trong năm học (DOT_1 Tháng 5 – Kỹ thuật & DOT_2 Tháng 10 – Kinh tế/TT + bổ sung Kỹ thuật).
 */
@RestController
@RequestMapping({"/api/kpi/t104", "/kpi/t104"})
public class KpiT104Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT104Controller.class);

    // Feature flag: set to true to re-enable the detailed multi-sheet/major-breakdown T1.04 long form by default
    public static final boolean DEFAULT_LONG_FORM = false;

    public static final String TEMPLATE_FILENAME = "mau_t104_hoc_vuot_tien_do.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t104_accelerated_data and dbo.kpi_t104_major_breakdown are managed via migration V92.
    }

    List<KpiT103Controller.ProgramItem> loadUndergraduatePrograms() {
        List<KpiT103Controller.ProgramItem> list = new ArrayList<>();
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
                String group = KpiT103Controller.classifyFacultyGroup(code, name);
                list.add(new KpiT103Controller.ProgramItem(code, name, group));
            }
        } catch (Exception e) {
            log.warn("Could not load undergraduate programs for T1.04, using fallback list: {}", e.getMessage());
        }

        if (list.isEmpty()) {
            list = KpiT103Controller.defaultUndergraduatePrograms();
        }

        list.sort((a, b) -> {
            int ga = "KY_THUAT".equals(a.facultyGroup) ? 0 : 1;
            int gb = "KY_THUAT".equals(b.facultyGroup) ? 0 : 1;
            if (ga != gb) return Integer.compare(ga, gb);
            int cmp = a.code.compareToIgnoreCase(b.code);
            return cmp != 0 ? cmp : a.name.compareToIgnoreCase(b.name);
        });
        return list;
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t104/template - Download Excel template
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
            if (useLongForm) {
                List<KpiT103Controller.ProgramItem> programs = loadUndergraduatePrograms();
                data = buildDynamicTemplateWorkbook(programs);
            } else {
                byte[] staticData = loadStaticShortTemplate(TEMPLATE_FILENAME);
                if (staticData != null) {
                    data = staticData;
                } else {
                    String schoolYear = KpiT103Controller.extractSchoolYear(period);
                    data = buildShortTemplateWorkbook(schoolYear);
                }
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error generating T1.04 template (long_form={})", useLongForm, e);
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
            sheet.setColumnWidth(4, 4200);

            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 4));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 4));
            sheet.createRow(1).createCell(0)
                .setCellValue("BIỂU MẪU NHẬP LIỆU KPI T1.04 — TỶ LỆ SINH VIÊN HỌC VƯỢT TIẾN ĐỘ (TOÀN HỌC VIỆN)");

            Row headerRow = sheet.createRow(3);
            String[] headers = {
                "STT",
                "Năm học (*)",
                "SV hoàn thành CTĐT sớm (*)",
                "Tổng SV khóa học (*)",
                "Tỷ lệ (%)"
            };
            for (int col = 0; col < headers.length; col++) {
                headerRow.createCell(col).setCellValue(headers[col]);
            }

            Row dataRow = sheet.createRow(4);
            dataRow.createCell(0).setCellValue(1);
            dataRow.createCell(1).setCellValue(effectiveSchoolYear);
            dataRow.createCell(4).setCellFormula("IF(AND(ISNUMBER(D5),D5>0,ISNUMBER(C5)),ROUND(C5/D5*100,2),\"\")");

            sheet.addMergedRegion(new CellRangeAddress(6, 6, 0, 4));
            sheet.createRow(6).createCell(0)
                .setCellValue("Ghi chú: Chỉ nhập số nguyên toàn Học viện cho 1 năm học (khớp kỳ đang chọn). Hỗ trợ 2 đợt (Đợt 1 & Đợt 2); nếu Đợt 2 chỉ bổ sung SV hoàn thành CTĐT sớm thì có thể nhập Tổng SV khóa học = 0.");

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
            "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU RÚT GỌN KPI T1.04 — TỶ LỆ SINH VIÊN HỌC VƯỢT TIẾN ĐỘ",
            "1. Nhập số liệu tổng hợp toàn Học viện tại sheet \"TongHop\" cho 1 năm học khớp kỳ đang chọn.",
            "2. Cột C — SV hoàn thành CTĐT sớm (*): số nguyên >= 0.",
            "3. Cột D — Tổng SV khóa học (*): số nguyên >= 0 (Đợt 1 phải > 0; Đợt 2 bổ sung có thể nhập 0).",
            "4. Cột E — Tỷ lệ (%): tự động tính = (C5 / D5) × 100%.",
            "5. Hỗ trợ 2 đợt nhập liệu (Đợt 1 & Đợt 2). Khi cả 2 đợt đều có dữ liệu, hệ thống tự cộng dồn để tính tỷ lệ T1.04 toàn năm học."
        };

        for (int i = 0; i < lines.length; i++) {
            ws.createRow(i).createCell(0).setCellValue(lines[i]);
        }
    }

    static byte[] buildDynamicTemplateWorkbook(List<KpiT103Controller.ProgramItem> programs) throws Exception {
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

    private static void buildCampusSheet(
            XSSFWorkbook wb, String sheetName, String campusTitle,
            List<KpiT103Controller.ProgramItem> programs, TemplateStyles styles) {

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
        r1.setHeightInPoints(26);
        Cell c1 = r1.createCell(0);
        c1.setCellValue("BIỂU MẪU NHẬP LIỆU KPI T1.04 — TỶ LỆ SINH VIÊN HỌC VƯỢT TIẾN ĐỘ (" + campusTitle + ")");
        c1.setCellStyle(styles.sheetTitle);
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 5));

        // Row 3: Spacer
        Row r2 = sheet.createRow(2);
        r2.setHeightInPoints(8);

        // Row 4 (index 3): Table Header (6 columns A-F, numbers only, no % column, no Ghi chú)
        Row headerRow = sheet.createRow(3);
        headerRow.setHeightInPoints(32);
        String[] headers = {
            "TT",
            "Mã ngành /\nCTĐT",
            "Tên ngành / Chương trình đào tạo (Hệ Đại học)",
            "Khối ngành",
            "Tổng SV khóa học",
            "Số SV hoàn thành\nCTĐT sớm"
        };
        for (int col = 0; col < headers.length; col++) {
            Cell cell = headerRow.createCell(col);
            cell.setCellValue(headers[col]);
            cell.setCellStyle(col >= 4 ? styles.headerNumeric : styles.headerMain);
        }

        // Data rows starting at Row 5 (index 4)
        int startRow = 4;
        for (int i = 0; i < programs.size(); i++) {
            KpiT103Controller.ProgramItem p = programs.get(i);
            Row row = sheet.createRow(startRow + i);
            row.setHeightInPoints(21);
            boolean isEcon = "KINH_TE".equalsIgnoreCase(p.facultyGroup);

            Cell cTt = row.createCell(0);
            cTt.setCellValue(i + 1);
            cTt.setCellStyle(styles.lockedCenter);

            Cell cCode = row.createCell(1);
            cCode.setCellValue(p.code);
            cCode.setCellStyle(styles.lockedCenterBold);

            Cell cName = row.createCell(2);
            cName.setCellValue(p.name);
            cName.setCellStyle(styles.lockedLeft);

            Cell cGroup = row.createCell(3);
            cGroup.setCellValue(KpiT103Controller.facultyGroupDisplayLabel(p.facultyGroup));
            cGroup.setCellStyle(isEcon ? styles.groupEcon : styles.groupTech);

            for (int col = 4; col <= 5; col++) {
                Cell numCell = row.createCell(col);
                numCell.setBlank();
                numCell.setCellStyle(styles.editableInt);
            }
        }

        // Add 3 blank styled rows at bottom for any new programs
        int extraStart = startRow + programs.size();
        for (int k = 0; k < 3; k++) {
            Row row = sheet.createRow(extraStart + k);
            row.setHeightInPoints(21);
            Cell cTt = row.createCell(0);
            cTt.setBlank();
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
            new String[]{KpiT103Controller.GROUP_LABEL_TECH, KpiT103Controller.GROUP_LABEL_ECON}
        );
        CellRangeAddressList groupRange = new CellRangeAddressList(startRow, Math.max(extraStart + 30, 150), 3, 3);
        DataValidation validation = dvHelper.createValidation(dvConstraint, groupRange);
        validation.setShowErrorBox(false);
        sheet.addValidationData(validation);

        // Freeze header rows (Rows 1-4)
        sheet.createFreezePane(0, 4);

        // Column widths
        sheet.setColumnWidth(0, 1600);  // TT
        sheet.setColumnWidth(1, 3600);  // Mã ngành
        sheet.setColumnWidth(2, 14500); // Tên ngành / CTĐT
        sheet.setColumnWidth(3, 5200);  // Khối ngành
        sheet.setColumnWidth(4, 5200);  // Tổng SV khóa học
        sheet.setColumnWidth(5, 5600);  // Số SV hoàn thành CTĐT sớm
    }

    private static void buildGuideSheet(XSSFWorkbook wb, TemplateStyles styles) {
        XSSFSheet ws = wb.createSheet("Huongdan");
        ws.setColumnWidth(0, 32000);

        String[][] lines = {
            {"HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.04 — TỶ LỆ SINH VIÊN HỌC VƯỢT TIẾN ĐỘ", "TITLE"},
            {"", "NORMAL"},
            {"1. CẤU TRÚC BIỂU MẪU", "SECTION"},
            {"   • Sheet \"HN\": Cơ sở Hà Nội (BVH); Sheet \"HCM\": Cơ sở TP. Hồ Chí Minh (BVS).", "NORMAL"},
            {"   • Danh sách ngành/CTĐT lấy tự động từ danh mục trình độ Đại học (mã 7xxxxxx), không bao gồm Sau đại học (8xxxxxx) và đơn vị không đào tạo.", "NORMAL"},
            {"   • Có thể thêm ngành/CTĐT mới trực tiếp ở cuối bảng và chọn Khối ngành tương ứng.", "NORMAL"},
            {"", "NORMAL"},
            {"2. QUY TẮC NHẬP SỐ LIỆU (CHỈ NHẬP SỐ NGUYÊN — KHÔNG NHẬP TỶ LỆ %)", "SECTION"},
            {"   • Chỉ nhập số nguyên vào 2 cột: Tổng SV khóa học và Số SV hoàn thành CTĐT sớm.", "NORMAL"},
            {"   • Hệ thống tự động tính tỷ lệ (%) cho từng ngành, từng khối ngành, từng cơ sở và Toàn Học viện.", "NORMAL"},
            {"   • Các ngành chưa có dữ liệu trong đợt hiện tại: để trống (hoặc 0), hệ thống sẽ tự bỏ qua.", "NORMAL"},
            {"", "NORMAL"},
            {"3. QUY TRÌNH NHẬP THEO 2 ĐỢT TRONG NĂM HỌC", "SECTION"},
            {"   • Đợt 1 (Tháng 5 – Khối Kỹ thuật): Nhập số liệu các ngành Khối Kỹ thuật.", "NORMAL"},
            {"   • Đợt 2 (Tháng 10 – Khối Kinh tế & TT + bổ sung Kỹ thuật): Nhập số liệu Khối Kinh tế & TT; nếu có SV Kỹ thuật hoàn thành sớm bổ sung ở Đợt 2, chỉ điền số SV hoàn thành sớm BỔ SUNG của Đợt 2 (hệ thống tự cộng dồn tử số và giữ nguyên mẫu số Tổng SV khóa học).", "IMPORTANT"},
            {"", "NORMAL"},
            {"4. CÔNG THỨC TÍNH KPI T1.04", "SECTION"},
            {"   • KPI T1.04 = (Tổng SV hoàn thành CTĐT sớm Toàn Học viện) / (Tổng SV khóa học Toàn Học viện) × 100%", "IMPORTANT"}
        };

        for (int i = 0; i < lines.length; i++) {
            Row r = ws.createRow(i);
            r.setHeightInPoints("TITLE".equals(lines[i][1]) ? 26 : 20);
            Cell c = r.createCell(0);
            c.setCellValue(lines[i][0]);
            if ("TITLE".equals(lines[i][1])) c.setCellStyle(styles.sheetTitle);
            else if ("SECTION".equals(lines[i][1])) c.setCellStyle(styles.guideSection);
            else if ("IMPORTANT".equals(lines[i][1])) c.setCellStyle(styles.guideImportant);
            else c.setCellStyle(styles.guideNormal);
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t104/upload
    //    - Short form (default, long_form=false): 1-sheet whole-institute upload
    //    - Long form (long_form=true): HN & HCM multi-sheet upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadAcceleratedData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam,
            @RequestParam(value = "batch_label", required = false) String batchLabelParam,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {

        boolean useLongForm = DEFAULT_LONG_FORM || longForm;
        if (!useLongForm) {
            return uploadShortAcceleratedData(file, period, batchCodeParam, batchLabelParam, uploadedBy);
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

            String normalizedPeriod = KpiT103Controller.normalizePeriod(period);
            String batchCode = KpiT103Controller.normalizeBatchCode(batchCodeParam);
            String batchLabel = (batchLabelParam != null && !batchLabelParam.trim().isEmpty())
                    ? batchLabelParam.trim()
                    : KpiT103Controller.defaultBatchLabel(batchCode);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "upload.xlsx";
            String batchId = UUID.randomUUID().toString();

            SheetData hnData = (hnSheet != null) ? parseSheet(hnSheet, evaluator, "HN") : new SheetData("HN");
            SheetData hcmData = (hcmSheet != null) ? parseSheet(hcmSheet, evaluator, "HCM") : new SheetData("HCM");

            FacultyGroupStats aggTechnical = aggregateFaculty(hnData.technical, hcmData.technical);
            FacultyGroupStats aggEconomics = aggregateFaculty(hnData.economics, hcmData.economics);
            FacultyGroupStats aggTotal = aggregateFaculty(aggTechnical, aggEconomics);
            FacultyGroupStats hnTotal = aggregateFaculty(hnData.technical, hnData.economics);
            FacultyGroupStats hcmTotal = aggregateFaculty(hcmData.technical, hcmData.economics);

            List<SummaryRowToInsert> summaryRows = Arrays.asList(
                new SummaryRowToInsert(normalizedPeriod, "HN", "KY_THUAT", hnData.technical),
                new SummaryRowToInsert(normalizedPeriod, "HN", "KINH_TE", hnData.economics),
                new SummaryRowToInsert(normalizedPeriod, "HN", "TONG_HOP", hnTotal),
                new SummaryRowToInsert(normalizedPeriod, "HCM", "KY_THUAT", hcmData.technical),
                new SummaryRowToInsert(normalizedPeriod, "HCM", "KINH_TE", hcmData.economics),
                new SummaryRowToInsert(normalizedPeriod, "HCM", "TONG_HOP", hcmTotal),
                new SummaryRowToInsert(normalizedPeriod, "ALL", "KY_THUAT", aggTechnical),
                new SummaryRowToInsert(normalizedPeriod, "ALL", "KINH_TE", aggEconomics),
                new SummaryRowToInsert(normalizedPeriod, "ALL", "TONG_HOP", aggTotal)
            );

            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_accelerated_data WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_major_breakdown WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );

            String insertSummarySql =
                "INSERT INTO dbo.kpi_t104_accelerated_data " +
                "(period_code, batch_code, batch_label, file_name, campus, faculty_group, " +
                " total_cohort_students, early_graduated_students, accelerated_rate, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    SummaryRowToInsert r = summaryRows.get(i);
                    ps.setNString(1, r.periodCode);
                    ps.setNString(2, batchCode);
                    ps.setNString(3, batchLabel);
                    ps.setNString(4, originalFilename);
                    ps.setNString(5, r.campus);
                    ps.setNString(6, r.facultyGroup);
                    ps.setInt(7, r.stats.totalCohortStudents);
                    ps.setInt(8, r.stats.earlyGraduatedStudents);
                    ps.setBigDecimal(9, java.math.BigDecimal.valueOf(r.stats.rate));
                    if (uploadedBy != null) ps.setInt(10, uploadedBy);
                    else ps.setNull(10, Types.INTEGER);
                    ps.setNString(11, batchId);
                }

                @Override
                public int getBatchSize() {
                    return summaryRows.size();
                }
            });

            List<MajorRow> allMajors = new ArrayList<>();
            for (MajorRow m : hnData.majors) if (!m.isAllZero()) allMajors.add(m);
            for (MajorRow m : hcmData.majors) if (!m.isAllZero()) allMajors.add(m);

            if (!allMajors.isEmpty()) {
                String insertMajorSql =
                    "INSERT INTO dbo.kpi_t104_major_breakdown " +
                    "(period_code, batch_code, campus, faculty_group, major_code, major_name, " +
                    " total_cohort_students, early_graduated_students, accelerated_rate, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

                jdbcTemplate.batchUpdate(insertMajorSql, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        MajorRow m = allMajors.get(i);
                        ps.setNString(1, normalizedPeriod);
                        ps.setNString(2, batchCode);
                        ps.setNString(3, m.campus);
                        ps.setNString(4, m.facultyGroup);
                        ps.setNString(5, truncate(m.majorCode, 50));
                        ps.setNString(6, truncate(m.majorName, 255));
                        ps.setInt(7, m.totalCohortStudents);
                        ps.setInt(8, m.earlyGraduatedStudents);
                        ps.setBigDecimal(9, java.math.BigDecimal.valueOf(m.rate));
                        ps.setNString(10, batchId);
                    }

                    @Override
                    public int getBatchSize() {
                        return allMajors.size();
                    }
                });
            }

            JSONObject responseJson = buildPeriodResponse(normalizedPeriod, null);
            responseJson.put("uploaded_batch_code", batchCode);
            responseJson.put("uploaded_batch_label", batchLabel);
            responseJson.put("batch_id", batchId);
            responseJson.put("message",
                "Đã lưu " + batchLabel + " (" + originalFilename + ") thành công. " +
                "Tỷ lệ KPI T1.04 tổng hợp năm học: " + responseJson.optDouble("ratio", 0.0) + "%.");

            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error processing T1.04 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý file Excel T1.04: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    /**
     * Handle short-form whole-institute Excel upload for DOT_1 or DOT_2.
     * Required columns: Năm học, SV hoàn thành CTĐT sớm, Tổng SV khóa học.
     */
    private ResponseEntity<String> uploadShortAcceleratedData(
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
                String nm = KpiT103Controller.normalizeText(workbook.getSheetName(i));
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

            // Locate header row containing Năm học, SV hoàn thành CTĐT sớm, Tổng SV khóa học
            int headerRowIdx = -1;
            int yearCol = -1;
            int earlyCol = -1;
            int totalCol = -1;

            int maxScan = Math.min(targetSheet.getLastRowNum(), 12);
            for (int r = 0; r <= maxScan; r++) {
                Row row = targetSheet.getRow(r);
                if (row == null) continue;
                int yCol = -1, eCol = -1, tCol = -1;
                int lastCol = Math.min(row.getLastCellNum(), 20);
                for (int c = 0; c < lastCol; c++) {
                    String h = KpiT103Controller.normalizeText(getCellString(row, c));
                    if (h.isEmpty()) continue;
                    if (yCol == -1 && (h.contains("nam hoc") || h.contains("ky bao cao") || h.contains("nam / ky"))) {
                        yCol = c;
                    } else if (eCol == -1 && (h.contains("hoan thanh") || h.contains("vuot tien do") || h.contains("tot nghiep som") || h.contains("som"))) {
                        eCol = c;
                    } else if (tCol == -1 && (h.contains("tong sv") || h.contains("khoa hoc") || h.contains("tong so sv"))) {
                        tCol = c;
                    }
                }
                if (yCol >= 0 && eCol >= 0 && tCol >= 0) {
                    headerRowIdx = r;
                    yearCol = yCol;
                    earlyCol = eCol;
                    totalCol = tCol;
                    break;
                }
            }

            if (headerRowIdx < 0) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy đủ các cột bắt buộc: 'Năm học', 'SV hoàn thành CTĐT sớm', 'Tổng SV khóa học'. Vui lòng sử dụng file mẫu T1.04 mới.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String normalizedPeriod = KpiT103Controller.normalizePeriod(period);
            String expectedSchoolYear = KpiT103Controller.extractSchoolYear(normalizedPeriod);
            String batchCode = KpiT103Controller.normalizeBatchCode(batchCodeParam);
            String batchLabel = (batchLabelParam != null && !batchLabelParam.trim().isEmpty())
                    ? batchLabelParam.trim()
                    : KpiT103Controller.defaultShortBatchLabel(batchCode);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "upload.xlsx";

            List<String> distinctYears = new ArrayList<>();
            int validRows = 0;
            int earlyGraduatedStudents = 0;
            int totalCohortStudents = 0;
            String firstRowYear = null;

            for (int r = headerRowIdx + 1; r <= targetSheet.getLastRowNum(); r++) {
                Row row = targetSheet.getRow(r);
                if (row == null) continue;
                String firstCellNorm = KpiT103Controller.normalizeText(getCellString(row, 0));
                if (firstCellNorm.startsWith("ghi chu") || firstCellNorm.startsWith("luu y") || firstCellNorm.startsWith("huong dan")) {
                    break;
                }
                String rawYear = getCellString(row, yearCol).trim();
                String rawEarly = getRawCellText(row, earlyCol, evaluator).trim();
                String rawTot = getRawCellText(row, totalCol, evaluator).trim();

                if (rawYear.isEmpty() && rawEarly.isEmpty() && rawTot.isEmpty()) {
                    continue;
                }
                if (rawEarly.isEmpty() && rawTot.isEmpty()) {
                    if (rawYear.isEmpty()) continue;
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": Vui lòng nhập số liệu 'SV hoàn thành CTĐT sớm' và 'Tổng SV khóa học'.");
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

                Integer eVal = parseNonNegativeStrictInt(row, earlyCol, evaluator);
                Integer tVal = parseNonNegativeStrictInt(row, totalCol, evaluator);
                if (eVal == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": 'SV hoàn thành CTĐT sớm' phải là số nguyên không âm.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (tVal == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Dòng " + (r + 1) + ": 'Tổng SV khóa học' phải là số nguyên không âm.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                earlyGraduatedStudents = eVal;
                totalCohortStudents = tVal;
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
                result.put("message", "Biểu mẫu rút gọn T1.04 chỉ chấp nhận 1 dòng số liệu toàn Học viện cho mỗi đợt.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (period != null && !period.trim().isEmpty() && firstRowYear != null && !firstRowYear.equals(expectedSchoolYear)) {
                result.put("status", "ERROR");
                result.put("message", "Năm học trong tệp (" + firstRowYear + ") không khớp với kỳ dữ liệu đang chọn trên thẻ KPI (" + expectedSchoolYear + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (earlyGraduatedStudents == 0 && totalCohortStudents == 0) {
                result.put("status", "ERROR");
                result.put("message", "Số liệu 'SV hoàn thành CTĐT sớm' và 'Tổng SV khóa học' không được đồng thời bằng 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (KpiT103Controller.BATCH_DOT_1.equals(batchCode) && totalCohortStudents <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tại Đợt 1, 'Tổng SV khóa học' phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double rate = totalCohortStudents > 0 ? KpiT103Controller.round2(earlyGraduatedStudents * 100.0 / totalCohortStudents) : 0.0;
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_accelerated_data WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_major_breakdown WHERE period_code = ? AND batch_code = ?",
                normalizedPeriod, batchCode
            );

            String insertSummarySql =
                "INSERT INTO dbo.kpi_t104_accelerated_data " +
                "(period_code, batch_code, batch_label, file_name, campus, faculty_group, " +
                " total_cohort_students, early_graduated_students, accelerated_rate, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            final int eFinal = earlyGraduatedStudents;
            final int tFinal = totalCohortStudents;
            final double rFinal = rate;

            jdbcTemplate.update(insertSummarySql, ps -> {
                ps.setNString(1, normalizedPeriod);
                ps.setNString(2, batchCode);
                ps.setNString(3, batchLabel);
                ps.setNString(4, originalFilename);
                ps.setNString(5, "ALL");
                ps.setNString(6, "TONG_HOP");
                ps.setInt(7, tFinal);
                ps.setInt(8, eFinal);
                ps.setBigDecimal(9, java.math.BigDecimal.valueOf(rFinal));
                if (uploadedBy != null) ps.setInt(10, uploadedBy);
                else ps.setNull(10, Types.INTEGER);
                ps.setNString(11, batchId);
            });

            JSONObject responseJson = buildPeriodResponse(normalizedPeriod, null);
            responseJson.put("uploaded_batch_code", batchCode);
            responseJson.put("uploaded_batch_label", batchLabel);
            responseJson.put("batch_id", batchId);
            responseJson.put("message",
                "Đã lưu " + batchLabel + " (" + originalFilename + ") thành công. " +
                "Tỷ lệ KPI T1.04 tổng hợp năm học: " + responseJson.optDouble("ratio", 0.0) + "%.");

            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error processing short-form T1.04 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý file Excel T1.04: " + e.getMessage());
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
    // 3. GET /kpi/t104/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getAcceleratedData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam,
            @RequestParam(value = "exact_period", defaultValue = "false") boolean exactPeriod) {

        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = KpiT103Controller.normalizePeriod(period);
            String resolvedPeriod = resolveStoredPeriod(normalizedPeriod, period, exactPeriod);

            if (resolvedPeriod == null) {
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Chưa có dữ liệu học vượt tiến độ cho chu kỳ " + period);
                return ResponseEntity.ok(result.toString());
            }

            String filterBatch = null;
            if (batchCodeParam != null && !batchCodeParam.trim().isEmpty()
                    && !"ALL".equalsIgnoreCase(batchCodeParam.trim())) {
                filterBatch = KpiT103Controller.normalizeBatchCode(batchCodeParam);
            }

            JSONObject responseJson = buildPeriodResponse(resolvedPeriod, filterBatch);
            return ResponseEntity.ok(responseJson.toString());

        } catch (Exception e) {
            log.error("Error retrieving T1.04 accelerated graduation data", e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. DELETE /kpi/t104/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteAcceleratedData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period,
            @RequestParam(value = "batch_code", required = false) String batchCodeParam) {

        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = KpiT103Controller.normalizePeriod(period);
            boolean deleteAll = (batchCodeParam == null || batchCodeParam.trim().isEmpty()
                    || "ALL".equalsIgnoreCase(batchCodeParam.trim()));

            if (deleteAll) {
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t104_accelerated_data WHERE period_code = ? OR period_code = ?",
                    normalizedPeriod, period
                );
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t104_major_breakdown WHERE period_code = ? OR period_code = ?",
                    normalizedPeriod, period
                );
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Đã xóa toàn bộ dữ liệu KPI T1.04 cho chu kỳ " + normalizedPeriod + ".");
                return ResponseEntity.ok(result.toString());
            }

            String batchCode = KpiT103Controller.normalizeBatchCode(batchCodeParam);
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_accelerated_data WHERE (period_code = ? OR period_code = ?) AND batch_code = ?",
                normalizedPeriod, period, batchCode
            );
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t104_major_breakdown WHERE (period_code = ? OR period_code = ?) AND batch_code = ?",
                normalizedPeriod, period, batchCode
            );

            String remainingPeriod = resolveStoredPeriod(normalizedPeriod, period, true);
            if (remainingPeriod == null) {
                result.put("status", "EMPTY");
                result.put("period_code", normalizedPeriod);
                result.put("deleted_batch_code", batchCode);
                result.put("batch_count", 0);
                result.put("batches", new JSONArray());
                result.put("message", "Đã xóa " + KpiT103Controller.defaultBatchLabel(batchCode) + ". Hiện chưa còn đợt dữ liệu nào.");
                return ResponseEntity.ok(result.toString());
            }

            JSONObject updated = buildPeriodResponse(remainingPeriod, null);
            updated.put("deleted_batch_code", batchCode);
            updated.put("message", "Đã xóa " + KpiT103Controller.defaultBatchLabel(batchCode) + " và cập nhật lại số liệu tổng hợp năm học.");
            return ResponseEntity.ok(updated.toString());

        } catch (Exception e) {
            log.error("Error deleting T1.04 accelerated graduation data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu T1.04: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Period resolution & Response builder
    // -------------------------------------------------------------------------
    private String resolveStoredPeriod(String normalizedPeriod, String rawPeriod, boolean exactPeriod) {
        List<String> exact = jdbcTemplate.queryForList(
            "SELECT TOP 1 period_code FROM dbo.kpi_t104_accelerated_data WHERE period_code = ? OR period_code = ? ORDER BY id DESC",
            String.class, normalizedPeriod, rawPeriod
        );
        if (!exact.isEmpty()) return exact.get(0);

        Matcher syM = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(rawPeriod != null ? rawPeriod : normalizedPeriod);
        if (syM.find()) {
            String pattern = "%" + syM.group(1) + "-" + syM.group(2) + "%";
            List<String> matched = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code FROM dbo.kpi_t104_accelerated_data WHERE period_code LIKE ? ORDER BY id DESC",
                String.class, pattern
            );
            if (!matched.isEmpty()) return matched.get(0);
        }

        if (!exactPeriod) {
            List<String> latest = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code FROM dbo.kpi_t104_accelerated_data ORDER BY id DESC",
                String.class
            );
            if (!latest.isEmpty()) return latest.get(0);
        }
        return null;
    }

    private JSONObject buildPeriodResponse(String resolvedPeriod, String filterBatchCode) {
        String summarySql =
            "SELECT batch_code, batch_label, file_name, uploaded_at, uploaded_by, " +
            "       campus, faculty_group, total_cohort_students, early_graduated_students, accelerated_rate " +
            "FROM dbo.kpi_t104_accelerated_data " +
            "WHERE period_code = ? " +
            "ORDER BY batch_code, campus, faculty_group";

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(summarySql, resolvedPeriod);

        if (summaryRows.isEmpty()) {
            JSONObject empty = new JSONObject();
            empty.put("status", "EMPTY");
            empty.put("period_code", resolvedPeriod);
            empty.put("batch_count", 0);
            empty.put("batches", new JSONArray());
            empty.put("message", "Chưa có dữ liệu học vượt tiến độ cho chu kỳ " + resolvedPeriod);
            return empty;
        }

        String majorSql =
            "SELECT batch_code, campus, faculty_group, major_code, major_name, " +
            "       total_cohort_students, early_graduated_students, accelerated_rate " +
            "FROM dbo.kpi_t104_major_breakdown " +
            "WHERE period_code = ? " +
            "ORDER BY batch_code, campus, faculty_group, major_code, major_name";

        List<Map<String, Object>> majorRows = jdbcTemplate.queryForList(majorSql, resolvedPeriod);

        Map<String, BatchSnapshot> batchMap = new LinkedHashMap<>();
        for (Map<String, Object> r : summaryRows) {
            String bCode = KpiT103Controller.normalizeBatchCode(
                r.get("batch_code") != null ? String.valueOf(r.get("batch_code")) : KpiT103Controller.BATCH_DOT_1
            );
            BatchSnapshot snap = batchMap.computeIfAbsent(bCode, k -> {
                BatchSnapshot s = new BatchSnapshot(k);
                s.batchLabel = r.get("batch_label") != null && !String.valueOf(r.get("batch_label")).trim().isEmpty()
                        ? String.valueOf(r.get("batch_label"))
                        : KpiT103Controller.defaultBatchLabel(k);
                s.fileName = r.get("file_name") != null ? String.valueOf(r.get("file_name")) : null;
                s.uploadedAt = r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : null;
                s.uploadedBy = r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null;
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
            String bCode = KpiT103Controller.normalizeBatchCode(
                m.get("batch_code") != null ? String.valueOf(m.get("batch_code")) : KpiT103Controller.BATCH_DOT_1
            );
            BatchSnapshot snap = batchMap.get(bCode);
            if (snap == null) continue;
            MajorRow mr = new MajorRow();
            mr.campus = m.get("campus") != null ? String.valueOf(m.get("campus")) : "";
            mr.facultyGroup = m.get("faculty_group") != null ? String.valueOf(m.get("faculty_group")) : "KY_THUAT";
            mr.majorCode = m.get("major_code") != null ? String.valueOf(m.get("major_code")) : "";
            mr.majorName = m.get("major_name") != null ? String.valueOf(m.get("major_name")) : "";
            mr.totalCohortStudents = toInt(m.get("total_cohort_students"));
            mr.earlyGraduatedStudents = toInt(m.get("early_graduated_students"));
            mr.rate = toDouble(m.get("accelerated_rate"));
            snap.majors.add(mr);
        }

        List<BatchSnapshot> orderedBatches = new ArrayList<>();
        if (batchMap.containsKey(KpiT103Controller.BATCH_DOT_1)) orderedBatches.add(batchMap.get(KpiT103Controller.BATCH_DOT_1));
        if (batchMap.containsKey(KpiT103Controller.BATCH_DOT_2)) orderedBatches.add(batchMap.get(KpiT103Controller.BATCH_DOT_2));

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
        result.put("kpi_code", "T1.04");
        result.put("batch_count", orderedBatches.size());
        result.put("is_complete", orderedBatches.size() >= 2);
        result.put("is_short_form", isShortFormBatches(orderedBatches));
        result.put("selected_batch", filterBatchCode != null ? filterBatchCode : "ALL");
        result.put("ratio", combined.allTotal.rate);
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

    private static boolean isShortFormBatches(List<BatchSnapshot> batches) {
        if (batches == null || batches.isEmpty()) return false;
        for (BatchSnapshot b : batches) {
            if (b.hasCampusRows || (b.majors != null && !b.majors.isEmpty())) {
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
        if (batches == null || batches.isEmpty()) return res;

        // Short-form mode: whole-institute only (no HN/HCM campus rows and no major breakdown)
        if (isShortFormBatches(batches)) {
            int totalEarly = 0;
            int totalStudents = 0;
            LinkedHashSet<String> labels = new LinkedHashSet<>();
            for (BatchSnapshot b : batches) {
                labels.add(b.batchLabel != null && !b.batchLabel.trim().isEmpty()
                    ? b.batchLabel.trim()
                    : KpiT103Controller.defaultShortBatchLabel(b.batchCode));
                if (b.allTotal != null) {
                    totalEarly += b.allTotal.earlyGraduatedStudents;
                    totalStudents += b.allTotal.totalCohortStudents;
                }
            }

            FacultyGroupStats agg = new FacultyGroupStats();
            agg.earlyGraduatedStudents = totalEarly;
            agg.totalCohortStudents = totalStudents;
            recomputeFacultyRate(agg);
            res.allTotal = agg;

            if (totalStudents > 0 && totalEarly > totalStudents) {
                res.warnings.add(String.format(
                    "Tổng SV hoàn thành CTĐT sớm (%,d) vượt quá Tổng SV khóa học (%,d) — vui lòng kiểm tra lại số liệu các đợt.",
                    totalEarly, totalStudents
                ));
            }

            if (batches.size() == 1) {
                BatchSnapshot b = batches.get(0);
                String lbl = b.batchLabel != null && !b.batchLabel.trim().isEmpty()
                    ? b.batchLabel.trim()
                    : KpiT103Controller.defaultShortBatchLabel(b.batchCode);
                String fileRef = (b.fileName != null && !b.fileName.isEmpty()) ? (" - \"" + b.fileName + "\"") : "";
                res.calcNote = String.format(
                    "[Tự động từ %s%s]: Toàn Học viện học vượt tiến độ: %,d / %,d SV khóa học → Tỷ lệ T1.04: %.2f%%.",
                    lbl, fileRef, totalEarly, totalStudents, agg.rate
                );
            } else {
                res.calcNote = String.format(
                    "[Tự động tổng hợp %d đợt (%s)]: Toàn Học viện học vượt tiến độ: %,d / %,d SV khóa học → Tỷ lệ T1.04: %.2f%%.",
                    batches.size(), String.join(" + ", labels), totalEarly, totalStudents, agg.rate
                );
            }
            return res;
        }

        if (batches.size() == 1) {
            BatchSnapshot b = batches.get(0);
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
                "[Tự động từ %s%s]: Toàn học viện học vượt tiến độ: %,d / %,d SV khóa học (Khối Kỹ thuật: %,d/%,d = %.2f%%, Khối Kinh tế: %,d/%,d = %.2f%%) → Tỷ lệ KPI T1.04: %.2f%%.",
                b.batchLabel != null ? b.batchLabel : KpiT103Controller.defaultBatchLabel(b.batchCode),
                fileRef,
                res.allTotal.earlyGraduatedStudents, res.allTotal.totalCohortStudents,
                res.allTechnical.earlyGraduatedStudents, res.allTechnical.totalCohortStudents, res.allTechnical.rate,
                res.allEconomics.earlyGraduatedStudents, res.allEconomics.totalCohortStudents, res.allEconomics.rate,
                res.allTotal.rate
            );
            return res;
        }

        // Combine majors per (campus, facultyGroup, majorCode, normalizedMajorName)
        Map<String, MajorRow> majorAggMap = new LinkedHashMap<>();
        for (BatchSnapshot b : batches) {
            for (MajorRow m : b.majors) {
                String campusKey = m.campus != null ? m.campus.trim().toUpperCase(Locale.ROOT) : "";
                String groupKey = m.facultyGroup != null ? m.facultyGroup.trim().toUpperCase(Locale.ROOT) : "KY_THUAT";
                String codeKey = m.majorCode != null ? m.majorCode.trim().toUpperCase(Locale.ROOT) : "";
                String nameKey = KpiT103Controller.normalizeText(m.majorName);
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
                agg.totalCohortStudents = Math.max(agg.totalCohortStudents, m.totalCohortStudents);
                agg.earlyGraduatedStudents += m.earlyGraduatedStudents;
            }
        }
        for (MajorRow agg : majorAggMap.values()) {
            recomputeMajorRate(agg);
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
            "[Tự động tổng hợp %d đợt (Đợt 1 + Đợt 2)]: Toàn học viện học vượt tiến độ: %,d / %,d SV khóa học (Khối Kỹ thuật: %,d/%,d = %.2f%%, Khối Kinh tế: %,d/%,d = %.2f%%) → Tỷ lệ KPI T1.04: %.2f%%.",
            batches.size(),
            res.allTotal.earlyGraduatedStudents, res.allTotal.totalCohortStudents,
            res.allTechnical.earlyGraduatedStudents, res.allTechnical.totalCohortStudents, res.allTechnical.rate,
            res.allEconomics.earlyGraduatedStudents, res.allEconomics.totalCohortStudents, res.allEconomics.rate,
            res.allTotal.rate
        );

        return res;
    }

    private static FacultyGroupStats combineCampusFaculty(
            List<BatchSnapshot> batches, String campus, String facultyGroup, List<MajorRow> combinedMajors) {

        int directTotal = 0;
        int directEarly = 0;

        for (BatchSnapshot b : batches) {
            FacultyGroupStats s = getCell(b, campus, facultyGroup);
            if (s == null) continue;
            directTotal = Math.max(directTotal, s.totalCohortStudents);
            directEarly += s.earlyGraduatedStudents;
        }

        int majorsTotal = 0;
        int majorsEarly = 0;
        boolean hasMajors = false;
        for (MajorRow m : combinedMajors) {
            if (campus.equalsIgnoreCase(m.campus) && facultyGroup.equalsIgnoreCase(m.facultyGroup)) {
                hasMajors = true;
                majorsTotal += m.totalCohortStudents;
                majorsEarly += m.earlyGraduatedStudents;
            }
        }

        FacultyGroupStats combined = new FacultyGroupStats();
        combined.totalCohortStudents = hasMajors ? Math.max(directTotal, majorsTotal) : directTotal;
        combined.earlyGraduatedStudents = (directEarly == 0 && hasMajors) ? majorsEarly : directEarly;
        recomputeFacultyRate(combined);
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
            if (m.totalCohortStudents > 0 && m.earlyGraduatedStudents > m.totalCohortStudents) {
                String label = (m.majorName != null && !m.majorName.isEmpty() && !m.majorName.equalsIgnoreCase(m.majorCode))
                        ? (m.majorCode + " – " + m.majorName)
                        : m.majorCode;
                res.warnings.add(String.format(
                    "Ngành %s (%s): Số SV hoàn thành CTĐT sớm cộng dồn (%,d) vượt quá Tổng SV khóa học (%,d) — vui lòng kiểm tra Đợt 2 chỉ nhập số bổ sung.",
                    label, m.campus, m.earlyGraduatedStudents, m.totalCohortStudents
                ));
            }
        }
    }

    private static void checkCellWarning(List<String> warnings, String label, FacultyGroupStats stats) {
        if (stats == null) return;
        if (stats.totalCohortStudents > 0 && stats.earlyGraduatedStudents > stats.totalCohortStudents) {
            warnings.add(String.format(
                "%s: Số SV hoàn thành CTĐT sớm cộng dồn (%,d) vượt quá Tổng SV khóa học (%,d) — vui lòng kiểm tra Đợt 2 chỉ nhập số bổ sung.",
                label, stats.earlyGraduatedStudents, stats.totalCohortStudents
            ));
        }
    }

    // -------------------------------------------------------------------------
    // Vertical Sheet Parsing
    // -------------------------------------------------------------------------
    static SheetData parseSheet(Sheet sheet, FormulaEvaluator evaluator, String campus) {
        SheetData sd = new SheetData(campus);
        VerticalHeaderSpec spec = detectVerticalHeader(sheet);
        if (spec == null) {
            return sd;
        }

        int lastRow = sheet.getLastRowNum();
        for (int r = spec.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String rawCode = spec.codeCol >= 0 ? getCellString(row, spec.codeCol).trim() : "";
            String rawName = spec.nameCol >= 0 ? getCellString(row, spec.nameCol).trim() : "";
            String rawGroup = spec.groupCol >= 0 ? getCellString(row, spec.groupCol).trim() : "";

            String normCode = KpiT103Controller.normalizeText(rawCode);
            String normName = KpiT103Controller.normalizeText(rawName);
            if (normCode.startsWith("tong") || normCode.startsWith("cong") || normCode.equals("total")
                    || normName.startsWith("tong cong") || normName.startsWith("tong so")
                    || normName.equals("tong") || normName.equals("total")) {
                continue;
            }

            int totalVal = spec.totalCol >= 0 ? getCellInt(row, spec.totalCol, evaluator) : 0;
            int earlyVal = spec.earlyCol >= 0 ? getCellInt(row, spec.earlyCol, evaluator) : 0;

            if (totalVal == 0 && earlyVal == 0) continue;
            if (rawCode.isEmpty() && rawName.isEmpty()) continue;

            String majorCode = !rawCode.isEmpty() ? rawCode : truncate(rawName, 50);
            String majorName = !rawName.isEmpty() ? rawName : majorCode;
            String facultyGroup = KpiT103Controller.parseFacultyGroupLabel(rawGroup, majorCode, majorName);

            MajorRow mr = new MajorRow();
            mr.campus = campus;
            mr.facultyGroup = facultyGroup;
            mr.majorCode = majorCode;
            mr.majorName = majorName;
            mr.totalCohortStudents = totalVal;
            mr.earlyGraduatedStudents = earlyVal;
            recomputeMajorRate(mr);
            sd.majors.add(mr);

            FacultyGroupStats bucket = "KINH_TE".equals(facultyGroup) ? sd.economics : sd.technical;
            bucket.totalCohortStudents += totalVal;
            bucket.earlyGraduatedStudents += earlyVal;
        }

        recomputeFacultyRate(sd.technical);
        recomputeFacultyRate(sd.economics);
        return sd;
    }

    private static VerticalHeaderSpec detectVerticalHeader(Sheet sheet) {
        int maxScan = Math.min(sheet.getLastRowNum(), 12);
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            VerticalHeaderSpec spec = new VerticalHeaderSpec();
            spec.headerRowIdx = r;
            int lastCol = Math.min(row.getLastCellNum(), 20);
            for (int c = 0; c < lastCol; c++) {
                String val = KpiT103Controller.normalizeText(getCellString(row, c));
                if (val.isEmpty()) continue;

                if (spec.codeCol == -1 && (val.contains("ma nganh") || val.contains("ma ct") || val.contains("ma don vi") || val.equals("ma"))) {
                    spec.codeCol = c;
                } else if (spec.nameCol == -1 && (val.contains("ten nganh") || val.contains("nganh dao tao") || val.contains("chuong trinh") || val.contains("don vi"))) {
                    spec.nameCol = c;
                } else if (spec.groupCol == -1 && (val.contains("khoi nganh") || val.equals("khoi"))) {
                    spec.groupCol = c;
                } else if (spec.totalCol == -1 && (val.contains("tong sv") || val.contains("khoa hoc") || val.contains("cuoi khoa"))) {
                    spec.totalCol = c;
                } else if (spec.earlyCol == -1 && (val.contains("som") || val.contains("vuot tien do") || val.contains("hoan thanh"))) {
                    spec.earlyCol = c;
                }
            }
            if (spec.totalCol >= 0 && spec.earlyCol >= 0) {
                return spec;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Helper Classes & Styles
    // -------------------------------------------------------------------------
    private static class VerticalHeaderSpec {
        int headerRowIdx = -1;
        int codeCol = -1;
        int nameCol = -1;
        int groupCol = -1;
        int totalCol = -1;
        int earlyCol = -1;
    }

    static class FacultyGroupStats {
        int totalCohortStudents = 0;
        int earlyGraduatedStudents = 0;
        double rate = 0.0;

        FacultyGroupStats() {}

        FacultyGroupStats(int totalCohortStudents, int earlyGraduatedStudents) {
            this.totalCohortStudents = totalCohortStudents;
            this.earlyGraduatedStudents = earlyGraduatedStudents;
            recomputeFacultyRate(this);
        }
    }

    static class MajorRow {
        String campus;
        String facultyGroup;
        String majorCode;
        String majorName;
        int totalCohortStudents = 0;
        int earlyGraduatedStudents = 0;
        double rate = 0.0;

        boolean isAllZero() {
            return totalCohortStudents == 0 && earlyGraduatedStudents == 0;
        }
    }

    static class BatchSnapshot {
        String batchCode;
        String batchLabel;
        String fileName;
        String uploadedAt;
        Integer uploadedBy;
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
        FacultyGroupStats technical = new FacultyGroupStats();
        FacultyGroupStats economics = new FacultyGroupStats();
        List<MajorRow> majors = new ArrayList<>();

        SheetData(String campus) {
            this.campus = campus;
        }
    }

    private static class SummaryRowToInsert {
        String periodCode;
        String campus;
        String facultyGroup;
        FacultyGroupStats stats;

        SummaryRowToInsert(String periodCode, String campus, String facultyGroup, FacultyGroupStats stats) {
            this.periodCode = periodCode;
            this.campus = campus;
            this.facultyGroup = facultyGroup;
            this.stats = stats;
        }
    }

    private static class TemplateStyles {
        final XSSFCellStyle orgTitle;
        final XSSFCellStyle sheetTitle;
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

            XSSFFont fImp = wb.createFont();
            fImp.setFontName("Calibri");
            fImp.setFontHeightInPoints((short) 10);
            fImp.setBold(true);
            fImp.setColor(new XSSFColor(new byte[]{(byte) 21, (byte) 128, (byte) 61}, null));
            guideImportant = wb.createCellStyle();
            guideImportant.setFont(fImp);
            guideImportant.setWrapText(true);

            guideNormal = wb.createCellStyle();
            guideNormal.setFont(fBody);
            guideNormal.setWrapText(true);
        }

        private static void applyThinBorders(XSSFCellStyle style) {
            style.setBorderTop(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
        }
    }

    private static void recomputeFacultyRate(FacultyGroupStats f) {
        if (f == null) return;
        f.rate = f.totalCohortStudents > 0 ? KpiT103Controller.round2(f.earlyGraduatedStudents * 100.0 / f.totalCohortStudents) : 0.0;
    }

    private static void recomputeMajorRate(MajorRow m) {
        if (m == null) return;
        m.rate = m.totalCohortStudents > 0 ? KpiT103Controller.round2(m.earlyGraduatedStudents * 100.0 / m.totalCohortStudents) : 0.0;
    }

    private static FacultyGroupStats copyStats(FacultyGroupStats src) {
        if (src == null) return new FacultyGroupStats();
        FacultyGroupStats c = new FacultyGroupStats();
        c.totalCohortStudents = src.totalCohortStudents;
        c.earlyGraduatedStudents = src.earlyGraduatedStudents;
        c.rate = src.rate;
        return c;
    }

    private static FacultyGroupStats aggregateFaculty(FacultyGroupStats a, FacultyGroupStats b) {
        FacultyGroupStats agg = new FacultyGroupStats();
        agg.totalCohortStudents = (a != null ? a.totalCohortStudents : 0) + (b != null ? b.totalCohortStudents : 0);
        agg.earlyGraduatedStudents = (a != null ? a.earlyGraduatedStudents : 0) + (b != null ? b.earlyGraduatedStudents : 0);
        recomputeFacultyRate(agg);
        return agg;
    }

    private static FacultyGroupStats rowToStats(Map<String, Object> r) {
        FacultyGroupStats f = new FacultyGroupStats();
        f.totalCohortStudents = toInt(r.get("total_cohort_students"));
        f.earlyGraduatedStudents = toInt(r.get("early_graduated_students"));
        f.rate = toDouble(r.get("accelerated_rate"));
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

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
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

    private JSONObject batchSnapshotToJson(BatchSnapshot b) {
        FacultyGroupStats hnTot = b.hnTotal != null ? b.hnTotal : aggregateFaculty(b.hnTechnical, b.hnEconomics);
        FacultyGroupStats hcmTot = b.hcmTotal != null ? b.hcmTotal : aggregateFaculty(b.hcmTechnical, b.hcmEconomics);
        FacultyGroupStats allTech = b.allTechnical != null ? b.allTechnical : aggregateFaculty(b.hnTechnical, b.hcmTechnical);
        FacultyGroupStats allEcon = b.allEconomics != null ? b.allEconomics : aggregateFaculty(b.hnEconomics, b.hcmEconomics);
        FacultyGroupStats allTot = b.allTotal != null ? b.allTotal : aggregateFaculty(allTech, allEcon);

        JSONObject obj = new JSONObject();
        obj.put("batch_code", b.batchCode);
        obj.put("batch_label", b.batchLabel != null ? b.batchLabel : KpiT103Controller.defaultBatchLabel(b.batchCode));
        obj.put("file_name", b.fileName != null ? b.fileName : JSONObject.NULL);
        obj.put("uploaded_at", b.uploadedAt != null ? b.uploadedAt : JSONObject.NULL);
        obj.put("uploaded_by", b.uploadedBy != null ? b.uploadedBy : JSONObject.NULL);
        obj.put("ratio", allTot.rate);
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
            mo.put("totalCohortStudents", m.totalCohortStudents);
            mo.put("earlyGraduatedStudents", m.earlyGraduatedStudents);
            mo.put("rate", m.rate);
            majorsArr.put(mo);
        }
        return majorsArr;
    }

    private JSONObject facultyToJson(FacultyGroupStats f) {
        JSONObject obj = new JSONObject();
        obj.put("totalCohortStudents", f != null ? f.totalCohortStudents : 0);
        obj.put("earlyGraduatedStudents", f != null ? f.earlyGraduatedStudents : 0);
        obj.put("rate", f != null ? f.rate : 0.0);
        return obj;
    }
}
