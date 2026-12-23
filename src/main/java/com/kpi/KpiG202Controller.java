package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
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
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG202Controller - Combined REST endpoints for KPI G2.02 & KPI G2.07 (P. TCCB-LĐ)
 * - G2.02: "Tỷ lệ GV có chứng chỉ NVSP" = GV có chứng chỉ / tổng GV × 100%
 * - G2.07: "Tỷ lệ GV có chứng chỉ ngoại ngữ" = GV đạt chuẩn / tổng GV × 100%
 * Both KPIs share the same denominator (tổng GV) and can be updated in a single input flow.
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 */
@RestController
@RequestMapping({"/api/kpi/g202", "/kpi/g202", "/api/kpi/g207", "/kpi/g207"})
public class KpiG202Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG202Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g202_g207_chung_chi_gv.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_g202_g207_summary and dbo.kpi_g202_g207_lecturer_details are managed via migration V53.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        String clean = raw.trim();
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (m.find()) {
            return m.group(1) + "-" + m.group(2);
        }
        return null;
    }

    private String normalizePeriod(String period, String fallbackSchoolYear) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase();
        }
        if (fallbackSchoolYear != null) {
            return "SCHOOLYEAR_" + fallbackSchoolYear;
        }
        return "SCHOOLYEAR_2025-2026";
    }

    private String normalizeKpiCode(String kpiCode) {
        if (kpiCode != null && kpiCode.trim().equalsIgnoreCase("G2.07")) {
            return "G2.07";
        }
        return "G2.02";
    }

    private List<Map<String, Object>> fetchActiveLecturersFromPersonnel() {
        try {
            return jdbcTemplate.queryForList(
                "SELECT p.id AS personnel_id, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(p.maCanBo)), ''), '') AS lecturer_code, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(p.fullname)), ''), '') AS lecturer_name, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(p.emailCanBo)), ''), p.email, '') AS email, " +
                "       COALESCE(o.ten, N'Chưa phân đơn vị') AS unit_name, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(p.tenChucVu)), ''), N'Giảng viên') AS position_title " +
                "FROM dbo.personnel p " +
                "LEFT JOIN dbo.orgs o ON p.donViL3Id = o.id " +
                "WHERE (p.isDeleted = 0 OR p.isDeleted IS NULL) " +
                "  AND p.trangThai = N'Đang làm việc' " +
                "  AND p.tenChucVu LIKE N'%Giảng viên%' " +
                "ORDER BY o.ten ASC, p.fullname ASC"
            );
        } catch (Exception e) {
            log.warn("Could not query dbo.personnel for active lecturers: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/g202/template & /kpi/g207/template
    //    Dynamically generate Excel template pre-filled with active lecturers
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            List<Map<String, Object>> lecturers = fetchActiveLecturersFromPersonnel();
            if (!lecturers.isEmpty()) {
                byte[] bytes = buildDynamicTemplateWorkbook(lecturers);
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
                headers.setContentLength(bytes.length);
                return ResponseEntity.ok().headers(headers).body(bytes);
            }

            // Fallback to static template file
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error generating/downloading G2.02/G2.07 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] buildDynamicTemplateWorkbook(List<Map<String, Object>> lecturers) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            // Styles
            XSSFCellStyle titleStyle = wb.createCellStyle();
            XSSFFont titleFont = wb.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setColor(IndexedColors.WHITE.getIndex());
            titleStyle.setFont(titleFont);
            titleStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 30, (byte) 58, (byte) 138}, null));
            titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            titleStyle.setAlignment(HorizontalAlignment.CENTER);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFCellStyle subStyle = wb.createCellStyle();
            XSSFFont subFont = wb.createFont();
            subFont.setItalic(true);
            subFont.setFontHeightInPoints((short) 10);
            subFont.setColor(new XSSFColor(new byte[]{(byte) 30, (byte) 64, (byte) 175}, null));
            subStyle.setFont(subFont);
            subStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 239, (byte) 246, (byte) 255}, null));
            subStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            subStyle.setAlignment(HorizontalAlignment.CENTER);
            subStyle.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFCellStyle headerStyle = wb.createCellStyle();
            XSSFFont headerFont = wb.createFont();
            headerFont.setBold(true);
            headerFont.setFontHeightInPoints((short) 11);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 37, (byte) 99, (byte) 235}, null));
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(true);
            applyThinBorders(headerStyle);

            XSSFCellStyle inputStyle = wb.createCellStyle();
            inputStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 254, (byte) 249, (byte) 195}, null));
            inputStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            inputStyle.setAlignment(HorizontalAlignment.RIGHT);
            inputStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            inputStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0"));
            applyThinBorders(inputStyle);

            XSSFCellStyle inputCenterStyle = wb.createCellStyle();
            inputCenterStyle.cloneStyleFrom(inputStyle);
            inputCenterStyle.setAlignment(HorizontalAlignment.CENTER);
            inputCenterStyle.setDataFormat((short) 0);

            XSSFCellStyle inputLeftStyle = wb.createCellStyle();
            inputLeftStyle.cloneStyleFrom(inputStyle);
            inputLeftStyle.setAlignment(HorizontalAlignment.LEFT);
            inputLeftStyle.setDataFormat((short) 0);

            XSSFCellStyle formulaStyle = wb.createCellStyle();
            XSSFFont fFont = wb.createFont();
            fFont.setBold(true);
            fFont.setColor(new XSSFColor(new byte[]{(byte) 22, (byte) 101, (byte) 52}, null));
            formulaStyle.setFont(fFont);
            formulaStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 220, (byte) 252, (byte) 231}, null));
            formulaStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            formulaStyle.setAlignment(HorizontalAlignment.RIGHT);
            formulaStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            formulaStyle.setDataFormat(wb.createDataFormat().getFormat("0.00"));
            applyThinBorders(formulaStyle);

            XSSFCellStyle lockedStyle = wb.createCellStyle();
            lockedStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 248, (byte) 250, (byte) 252}, null));
            lockedStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            lockedStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            applyThinBorders(lockedStyle);

            XSSFCellStyle lockedCenterStyle = wb.createCellStyle();
            lockedCenterStyle.cloneStyleFrom(lockedStyle);
            lockedCenterStyle.setAlignment(HorizontalAlignment.CENTER);

            // =================================================================
            // SHEET 1: Tong hop theo nam hoc
            // =================================================================
            XSSFSheet ws1 = wb.createSheet("Tong hop theo nam hoc");
            ws1.createFreezePane(0, 5);

            Row r0 = ws1.createRow(0);
            r0.setHeightInPoints(28);
            Cell c0 = r0.createCell(0);
            c0.setCellValue("BIỂU MẪU DÙNG CHUNG KPI G2.02 & G2.07 - CHỨNG CHỈ GIẢNG VIÊN (P. TCCB-LĐ)");
            c0.setCellStyle(titleStyle);
            ws1.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, 6));

            Row r1 = ws1.createRow(1);
            r1.setHeightInPoints(20);
            Cell c1 = r1.createCell(0);
            c1.setCellValue("G2.02: Tỷ lệ GV có CC NVSP = GV có CC NVSP / Tổng GV × 100%   |   G2.07: Tỷ lệ GV có CC Ngoại ngữ = GV đạt chuẩn NN / Tổng GV × 100%");
            c1.setCellStyle(subStyle);
            ws1.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(1, 1, 0, 6));

            Row r2 = ws1.createRow(2);
            r2.setHeightInPoints(20);
            Cell c2 = r2.createCell(0);
            c2.setCellValue("Hướng dẫn: Điền số liệu vào ô màu vàng. Nếu đánh dấu chi tiết ở Sheet 'Danh sach giang vien' (" + lecturers.size() + " GV đang làm việc), có thể để trống cột C, D, E ở năm học tương ứng để hệ thống tự tổng hợp.");
            ws1.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(2, 2, 0, 6));

            String[] h1 = {
                "STT", "Năm học", "Tổng số GV\n(Mẫu số chung)", "Số GV có CC NVSP\n(Tử số G2.02)",
                "Số GV đạt chuẩn NN\n(Tử số G2.07)",
                "Tỷ lệ G2.02\nNVSP (%)", "Tỷ lệ G2.07\nNgoại ngữ (%)"
            };
            Row hr1 = ws1.createRow(4);
            hr1.setHeightInPoints(32);
            for (int i = 0; i < h1.length; i++) {
                Cell cell = hr1.createCell(i);
                cell.setCellValue(h1[i]);
                cell.setCellStyle(headerStyle);
            }

            String[] schoolYears = {"2022-2023", "2023-2024", "2024-2025", "2025-2026", "2026-2027"};
            for (int i = 0; i < schoolYears.length; i++) {
                int rIdx = 5 + i;
                int excelRow = rIdx + 1;
                Row row = ws1.createRow(rIdx);
                row.setHeightInPoints(22);

                Cell sttCell = row.createCell(0);
                sttCell.setCellValue(i + 1);
                sttCell.setCellStyle(lockedCenterStyle);

                Cell syCell = row.createCell(1);
                syCell.setCellValue(schoolYears[i]);
                syCell.setCellStyle(lockedCenterStyle);

                for (int col = 2; col <= 4; col++) {
                    Cell inCell = row.createCell(col);
                    inCell.setCellStyle(inputStyle);
                }

                Cell g202Cell = row.createCell(5);
                g202Cell.setCellFormula(String.format("IF(AND(ISNUMBER(C%d),C%d>0,ISNUMBER(D%d)),ROUND(D%d/C%d*100,2),\"\")", excelRow, excelRow, excelRow, excelRow, excelRow));
                g202Cell.setCellStyle(formulaStyle);

                Cell g207Cell = row.createCell(6);
                g207Cell.setCellFormula(String.format("IF(AND(ISNUMBER(C%d),C%d>0,ISNUMBER(E%d)),ROUND(E%d/C%d*100,2),\"\")", excelRow, excelRow, excelRow, excelRow, excelRow));
                g207Cell.setCellStyle(formulaStyle);
            }

            int[] w1 = {1800, 3800, 5200, 5200, 5200, 4200, 4500};
            for (int i = 0; i < w1.length; i++) ws1.setColumnWidth(i, w1[i]);

            // =================================================================
            // SHEET 2: Danh sach giang vien (pre-filled from dbo.personnel)
            // =================================================================
            XSSFSheet ws2 = wb.createSheet("Danh sach giang vien");
            ws2.createFreezePane(0, 4);

            Row s2r0 = ws2.createRow(0);
            s2r0.setHeightInPoints(26);
            Cell s2c0 = s2r0.createCell(0);
            s2c0.setCellValue("DANH SÁCH GIẢNG VIÊN - ĐÁNH DẤU CHỨNG CHỈ NVSP (G2.02) & NGOẠI NGỮ (G2.07)");
            s2c0.setCellStyle(titleStyle);
            ws2.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, 12));

            Row s2r1 = ws2.createRow(1);
            s2r1.setHeightInPoints(20);
            Cell s2c1 = s2r1.createCell(0);
            s2c1.setCellValue("Danh sách " + lecturers.size() + " giảng viên đang làm việc được đồng bộ từ hệ thống nhân sự. Đánh dấu vào các cột màu vàng (G..L).");
            s2c1.setCellStyle(subStyle);
            ws2.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(1, 1, 0, 12));

            String[] h2 = {
                "STT", "Mã cán bộ", "Họ và tên GV", "Đơn vị / Khoa", "Chức danh", "Email",
                "Có CC NVSP?\n(G2.02)", "Thông tin CC NVSP\n(Số hiệu / Ngày cấp)",
                "Đạt chuẩn NN?\n(G2.07)", "Loại CC Ngoại ngữ", "Trình độ / Điểm số",
                "Số hiệu / Ngày cấp CC NN", "ID hệ thống"
            };
            Row hr2 = ws2.createRow(3);
            hr2.setHeightInPoints(30);
            for (int i = 0; i < h2.length; i++) {
                Cell cell = hr2.createCell(i);
                cell.setCellValue(h2[i]);
                cell.setCellStyle(headerStyle);
            }

            for (int i = 0; i < lecturers.size(); i++) {
                Map<String, Object> lec = lecturers.get(i);
                Row row = ws2.createRow(4 + i);
                row.setHeightInPoints(20);

                Cell cStt = row.createCell(0);
                cStt.setCellValue(i + 1);
                cStt.setCellStyle(lockedCenterStyle);

                Cell cCode = row.createCell(1);
                cCode.setCellValue(Objects.toString(lec.get("lecturer_code"), ""));
                cCode.setCellStyle(lockedCenterStyle);

                Cell cName = row.createCell(2);
                cName.setCellValue(Objects.toString(lec.get("lecturer_name"), ""));
                cName.setCellStyle(lockedStyle);

                Cell cUnit = row.createCell(3);
                cUnit.setCellValue(Objects.toString(lec.get("unit_name"), ""));
                cUnit.setCellStyle(lockedStyle);

                Cell cPos = row.createCell(4);
                cPos.setCellValue(Objects.toString(lec.get("position_title"), ""));
                cPos.setCellStyle(lockedStyle);

                Cell cEmail = row.createCell(5);
                cEmail.setCellValue(Objects.toString(lec.get("email"), ""));
                cEmail.setCellStyle(lockedStyle);

                Cell cNvsp = row.createCell(6);
                cNvsp.setCellStyle(inputCenterStyle);

                Cell cNvspInfo = row.createCell(7);
                cNvspInfo.setCellStyle(inputLeftStyle);

                Cell cFl = row.createCell(8);
                cFl.setCellStyle(inputCenterStyle);

                Cell cFlType = row.createCell(9);
                cFlType.setCellStyle(inputCenterStyle);

                Cell cFlLevel = row.createCell(10);
                cFlLevel.setCellStyle(inputCenterStyle);

                Cell cFlInfo = row.createCell(11);
                cFlInfo.setCellStyle(inputLeftStyle);

                Cell cPid = row.createCell(12);
                cPid.setCellValue(Objects.toString(lec.get("personnel_id"), ""));
                cPid.setCellStyle(lockedCenterStyle);
            }

            int lastLecRow = Math.max(4, 3 + lecturers.size());
            DataValidationHelper dvHelper = ws2.getDataValidationHelper();
            DataValidation dvNvsp = dvHelper.createValidation(
                dvHelper.createExplicitListConstraint(new String[]{"Có", "Không"}),
                new CellRangeAddressList(4, lastLecRow, 6, 6)
            );
            ws2.addValidationData(dvNvsp);

            DataValidation dvFl = dvHelper.createValidation(
                dvHelper.createExplicitListConstraint(new String[]{"Đạt", "Chưa đạt"}),
                new CellRangeAddressList(4, lastLecRow, 8, 8)
            );
            ws2.addValidationData(dvFl);

            DataValidation dvFlType = dvHelper.createValidation(
                dvHelper.createExplicitListConstraint(new String[]{"IELTS", "TOEFL", "TOEIC", "VSTEP", "Khung NLNN 6 bậc", "Bằng ĐH/SĐH NN", "Khác"}),
                new CellRangeAddressList(4, lastLecRow, 9, 9)
            );
            ws2.addValidationData(dvFlType);

            int[] w2 = {1600, 3600, 6800, 7500, 5200, 6200, 3800, 6000, 3800, 4800, 4000, 6000, 6500};
            for (int i = 0; i < w2.length; i++) ws2.setColumnWidth(i, w2[i]);

            // =================================================================
            // SHEET 3: Huong dan
            // =================================================================
            XSSFSheet ws3 = wb.createSheet("Huong dan");
            ws3.setColumnWidth(0, 28000);
            String[] instructions = {
                "HƯỚNG DẪN NHẬP LIỆU DÙNG CHUNG KPI G2.02 & G2.07 (P. TCCB-LĐ)",
                "",
                "1. Hai chỉ số dùng chung mẫu số (Tổng số Giảng viên):",
                "   - KPI G2.02 (Tỷ lệ GV có chứng chỉ NVSP) = Số GV có chứng chỉ NVSP / Tổng số GV × 100%",
                "   - KPI G2.07 (Tỷ lệ GV có chứng chỉ ngoại ngữ) = Số GV đạt chuẩn ngoại ngữ / Tổng số GV × 100%",
                "   - Chu kỳ báo cáo: Năm học (SCHOOLYEAR_YYYY-YYYY).",
                "",
                "2. Có 2 cách nhập liệu trong cùng file mẫu:",
                "   - Cách A (Nhập tổng hợp nhanh trên Sheet 1 'Tong hop theo nam hoc'):",
                "     Điền trực tiếp các ô màu vàng: Tổng số GV (Cột C), Số GV có CC NVSP (Cột D), Số GV đạt chuẩn NN (Cột E).",
                "   - Cách B (Đánh dấu từng giảng viên trên Sheet 2 'Danh sach giang vien'):",
                "     Sheet 2 đã xuất sẵn danh sách giảng viên đang làm việc từ CSDL nhân sự.",
                "     Đánh dấu 'Có' (Cột G) cho GV có chứng chỉ NVSP và 'Đạt' (Cột I) cho GV đạt chuẩn Ngoại ngữ.",
                "     Nếu Cột C/D/E ở Sheet 1 cho năm học đang chọn được để trống, hệ thống tự động tổng hợp từ Sheet 2.",
                "",
                "3. Tải tệp lên một lần tại màn hình KPI G2.02 hoặc G2.07 — hệ thống tự động đồng bộ cả hai chỉ số!"
            };
            for (int i = 0; i < instructions.length; i++) {
                Row r = ws3.createRow(i);
                r.createCell(0).setCellValue(instructions[i]);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    private void applyThinBorders(XSSFCellStyle style) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/g202/upload & /kpi/g207/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadCertificateData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "G2.02") String kpiCode,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {

        JSONObject result = new JSONObject();
        String activeKpi = normalizeKpiCode(kpiCode);

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();
        String targetPeriod = normalizePeriod(period, null);
        String targetSchoolYear = normalizeSchoolYear(targetPeriod);
        if (targetSchoolYear == null) targetSchoolYear = "2025-2026";

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet summarySheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
            if (summarySheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Parse optional Sheet 2: Danh sach giang vien
            Sheet detailSheet = findDetailSheet(workbook);
            List<LecturerCertRow> parsedLecturers = new ArrayList<>();
            boolean detailSheetHasCertifications = false;
            if (detailSheet != null) {
                detailSheetHasCertifications = parseDetailSheet(detailSheet, evaluator, targetSchoolYear, batchId, parsedLecturers);
            }

            // Parse Sheet 1: Tong hop theo nam hoc
            int headerRowIdx = -1;
            int colStt = 0;
            int colYear = 1;
            int colTotal = 2;
            int colNvsp = 3;
            int colFl = 4;
            int colNotes = -1;

            for (int r = 0; r <= Math.min(15, summarySheet.getLastRowNum()); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("năm học")) {
                        headerRowIdx = r;
                        colYear = c;
                        break;
                    }
                }
                if (headerRowIdx >= 0) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                        if (val.contains("stt")) colStt = c;
                        else if (val.contains("tổng số gv") || val.contains("mẫu số")) colTotal = c;
                        else if (val.contains("nvsp") && !val.contains("tỷ lệ") && !val.contains("%")) colNvsp = c;
                        else if ((val.contains("ngoại ngữ") || val.contains("đạt chuẩn nn")) && !val.contains("tỷ lệ") && !val.contains("%")) colFl = c;
                        else if (val.contains("ghi chú")) colNotes = c;
                    }
                    break;
                }
            }

            if (headerRowIdx < 0) headerRowIdx = 4;

            List<CertSummaryRow> parsedSummaries = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();
            boolean targetYearFoundInSummary = false;

            for (int r = headerRowIdx + 1; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;

                String yearRaw = getCellString(row.getCell(colYear), evaluator);
                String sttRaw = getCellString(row.getCell(colStt), evaluator);
                if (sttRaw.toLowerCase().startsWith("ghi chú") || yearRaw.toLowerCase().startsWith("ghi chú")) {
                    break;
                }

                String schoolYear = normalizeSchoolYear(yearRaw);
                if (schoolYear == null) continue;

                boolean isTargetYear = schoolYear.equals(targetSchoolYear);
                String totalStr = getCellString(row.getCell(colTotal), evaluator);
                String nvspStr = getCellString(row.getCell(colNvsp), evaluator);
                String flStr = getCellString(row.getCell(colFl), evaluator);

                boolean allBlank = totalStr.isEmpty() && nvspStr.isEmpty() && flStr.isEmpty();
                if (allBlank && !(isTargetYear && detailSheetHasCertifications)) {
                    continue;
                }

                Integer totalVal = parseNonNegativeInt(row.getCell(colTotal), evaluator);
                Integer nvspVal = parseNonNegativeInt(row.getCell(colNvsp), evaluator);
                Integer flVal = parseNonNegativeInt(row.getCell(colFl), evaluator);

                // Auto-aggregate from Sheet 2 for target school year if Sheet 1 cells are empty
                if (isTargetYear && detailSheetHasCertifications && !parsedLecturers.isEmpty()) {
                    int lecTotal = parsedLecturers.size();
                    int lecNvsp = 0;
                    int lecFl = 0;
                    for (LecturerCertRow lr : parsedLecturers) {
                        if (lr.hasNvspCert) lecNvsp++;
                        if (lr.hasFlCert) lecFl++;
                    }
                    if (totalVal == null || totalVal <= 0) totalVal = lecTotal;
                    if (nvspVal == null) nvspVal = lecNvsp;
                    if (flVal == null) flVal = lecFl;
                }

                if (totalVal == null || totalVal <= 0) {
                    validationErrors.add("Năm học " + schoolYear + ": Tổng số GV (mẫu số chung) phải > 0.");
                    continue;
                }
                if (nvspVal == null || flVal == null) {
                    validationErrors.add("Năm học " + schoolYear + ": Số GV có CC NVSP hoặc Đạt chuẩn ngoại ngữ không hợp lệ.");
                    continue;
                }
                if (nvspVal > totalVal) {
                    validationErrors.add("Năm học " + schoolYear + ": Số GV có CC NVSP (" + nvspVal + ") vượt quá Tổng số GV (" + totalVal + ").");
                    continue;
                }
                if (flVal > totalVal) {
                    validationErrors.add("Năm học " + schoolYear + ": Số GV đạt chuẩn ngoại ngữ (" + flVal + ") vượt quá Tổng số GV (" + totalVal + ").");
                    continue;
                }

                double nvspRate = Math.round(((double) nvspVal / totalVal) * 10000.0) / 100.0;
                double flRate = Math.round(((double) flVal / totalVal) * 10000.0) / 100.0;
                Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

                CertSummaryRow sr = new CertSummaryRow();
                sr.rowOrder = sttVal != null ? sttVal : (parsedSummaries.size() + 1);
                sr.schoolYear = schoolYear;
                sr.periodCode = "SCHOOLYEAR_" + schoolYear;
                sr.totalLecturers = totalVal;
                sr.nvspCertifiedLecturers = nvspVal;
                sr.flCertifiedLecturers = flVal;
                sr.nvspRate = nvspRate;
                sr.flRate = flRate;
                sr.sourceMode = (isTargetYear && detailSheetHasCertifications) ? "EXCEL_ROSTER" : "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                sr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                parsedSummaries.add(sr);
                if (isTargetYear) targetYearFoundInSummary = true;
            }

            // If user only filled Sheet 2 and target year wasn't listed on Sheet 1
            if (!targetYearFoundInSummary && detailSheetHasCertifications && !parsedLecturers.isEmpty()) {
                int lecTotal = parsedLecturers.size();
                int lecNvsp = 0;
                int lecFl = 0;
                for (LecturerCertRow lr : parsedLecturers) {
                    if (lr.hasNvspCert) lecNvsp++;
                    if (lr.hasFlCert) lecFl++;
                }
                CertSummaryRow sr = new CertSummaryRow();
                sr.rowOrder = parsedSummaries.size() + 1;
                sr.schoolYear = targetSchoolYear;
                sr.periodCode = "SCHOOLYEAR_" + targetSchoolYear;
                sr.totalLecturers = lecTotal;
                sr.nvspCertifiedLecturers = lecNvsp;
                sr.flCertifiedLecturers = lecFl;
                sr.nvspRate = Math.round(((double) lecNvsp / lecTotal) * 10000.0) / 100.0;
                sr.flRate = Math.round(((double) lecFl / lecTotal) * 10000.0) / 100.0;
                sr.sourceMode = "EXCEL_ROSTER";
                sr.validationStatus = "OK";
                sr.notes = "Tổng hợp từ danh sách giảng viên (" + lecTotal + " GV)";
                sr.fileName = originalFilename;
                sr.batchId = batchId;
                parsedSummaries.add(sr);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> filePeriods = new LinkedHashSet<>();
            for (CertSummaryRow sr : parsedSummaries) {
                filePeriods.add(sr.periodCode != null ? sr.periodCode : ("SCHOOLYEAR_" + sr.schoolYear));
            }
            if (detailSheetHasCertifications) {
                for (LecturerCertRow lr : parsedLecturers) {
                    if (lr.schoolYear != null && !lr.schoolYear.trim().isEmpty()) {
                        filePeriods.add("SCHOOLYEAR_" + lr.schoolYear.trim());
                    }
                }
            }
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, filePeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Persist summary rows (replace per school_year)
            for (CertSummaryRow sr : parsedSummaries) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_summary WHERE school_year = ?", sr.schoolYear);
            }

            String insertSummarySql = "INSERT INTO dbo.kpi_g202_g207_summary " +
                    "(period_code, school_year, row_order, total_lecturers, nvsp_certified_lecturers, fl_certified_lecturers, " +
                    "nvsp_rate, fl_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    CertSummaryRow sr = parsedSummaries.get(i);
                    ps.setString(1, sr.periodCode);
                    ps.setString(2, sr.schoolYear);
                    ps.setInt(3, sr.rowOrder);
                    ps.setInt(4, sr.totalLecturers);
                    ps.setInt(5, sr.nvspCertifiedLecturers);
                    ps.setInt(6, sr.flCertifiedLecturers);
                    ps.setBigDecimal(7, BigDecimal.valueOf(sr.nvspRate));
                    ps.setBigDecimal(8, BigDecimal.valueOf(sr.flRate));
                    ps.setString(9, sr.sourceMode);
                    ps.setString(10, sr.validationStatus);
                    ps.setString(11, sr.notes);
                    ps.setString(12, sr.fileName);
                    if (uploadedBy != null) ps.setInt(13, uploadedBy);
                    else ps.setNull(13, Types.INTEGER);
                    ps.setString(14, sr.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedSummaries.size();
                }
            });

            // Persist lecturer details if Sheet 2 was actively filled
            if (detailSheetHasCertifications && !parsedLecturers.isEmpty()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?", targetSchoolYear);
                insertLecturerDetailsBatch(parsedLecturers);
            }

            // Sync BOTH G2.02 and G2.07 to kpi_data_points for each uploaded school year
            for (CertSummaryRow sr : parsedSummaries) {
                String g202Note = String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d GV có chứng chỉ NVSP → Tỷ lệ G2.02: %.2f%%.",
                    originalFilename, sr.schoolYear, sr.nvspCertifiedLecturers, sr.totalLecturers, sr.nvspRate
                );
                syncToKpiDataPoints("G2.02", sr.schoolYear, sr.periodCode, sr.nvspRate, g202Note, "EXCEL_UPLOAD");

                String g207Note = String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d GV đạt chuẩn ngoại ngữ → Tỷ lệ G2.07: %.2f%%.",
                    originalFilename, sr.schoolYear, sr.flCertifiedLecturers, sr.totalLecturers, sr.flRate
                );
                syncToKpiDataPoints("G2.07", sr.schoolYear, sr.periodCode, sr.flRate, g207Note, "EXCEL_UPLOAD");
            }

            invalidateCacheSafely();

            String finalPeriod = normalizePeriod(period, parsedSummaries.get(parsedSummaries.size() - 1).schoolYear);
            JSONObject responsePayload = buildDataResponse(finalPeriod, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI G2.02 & G2.07 thành công (" + parsedSummaries.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedSummaries.size());
            responsePayload.put("lecturer_detail_count", detailSheetHasCertifications ? parsedLecturers.size() : 0);
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing G2.02/G2.07 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/g202/data & /kpi/g207/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getCertificateData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "G2.02") String kpiCode) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String activeKpi = normalizeKpiCode(kpiCode);
            JSONObject response = buildDataResponse(normalizedPeriod, activeKpi);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.02/G2.07 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu G2.02/G2.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/g202/save & /kpi/g207/save (Quick manual summary save)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualSummary(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String rawPeriod = req.optString("period", "SCHOOLYEAR_2025-2026");
            String schoolYear = normalizeSchoolYear(req.optString("school_year", rawPeriod));
            if (schoolYear == null) schoolYear = "2025-2026";
            String periodCode = "SCHOOLYEAR_" + schoolYear;
            String activeKpi = normalizeKpiCode(req.optString("kpi_code", "G2.02"));

            int totalLecturers = req.optInt("total_lecturers", 0);
            int nvspCount = req.optInt("nvsp_certified_lecturers", 0);
            int flCount = req.optInt("fl_certified_lecturers", 0);
            String notes = req.optString("notes", "");
            Integer uploadedBy = req.has("uploaded_by") && !req.isNull("uploaded_by") ? req.optInt("uploaded_by") : null;

            if (totalLecturers <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số GV (mẫu số chung) phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (nvspCount < 0 || nvspCount > totalLecturers) {
                result.put("status", "ERROR");
                result.put("message", "Số GV có CC NVSP phải từ 0 đến Tổng số GV (" + totalLecturers + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (flCount < 0 || flCount > totalLecturers) {
                result.put("status", "ERROR");
                result.put("message", "Số GV đạt chuẩn ngoại ngữ phải từ 0 đến Tổng số GV (" + totalLecturers + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double nvspRate = Math.round(((double) nvspCount / totalLecturers) * 10000.0) / 100.0;
            double flRate = Math.round(((double) flCount / totalLecturers) * 10000.0) / 100.0;
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_summary WHERE school_year = ?", schoolYear);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g202_g207_summary " +
                "(period_code, school_year, row_order, total_lecturers, nvsp_certified_lecturers, fl_certified_lecturers, " +
                "nvsp_rate, fl_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_SUMMARY', N'OK', ?, N'Nhập tổng hợp trực tiếp', ?, ?)",
                periodCode, schoolYear, totalLecturers, nvspCount, flCount,
                BigDecimal.valueOf(nvspRate), BigDecimal.valueOf(flRate),
                notes, uploadedBy, batchId
            );

            String g202Note = String.format(
                "[Nhập trực tiếp G2.02 & G2.07]: Năm học %s có %,d / %,d GV có chứng chỉ NVSP → Tỷ lệ G2.02: %.2f%%.",
                schoolYear, nvspCount, totalLecturers, nvspRate
            );
            syncToKpiDataPoints("G2.02", schoolYear, periodCode, nvspRate, g202Note, "MANUAL_ENTRY");

            String g207Note = String.format(
                "[Nhập trực tiếp G2.02 & G2.07]: Năm học %s có %,d / %,d GV đạt chuẩn ngoại ngữ → Tỷ lệ G2.07: %.2f%%.",
                schoolYear, flCount, totalLecturers, flRate
            );
            syncToKpiDataPoints("G2.07", schoolYear, periodCode, flRate, g207Note, "MANUAL_ENTRY");

            invalidateCacheSafely();

            JSONObject resp = buildDataResponse(periodCode, activeKpi);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã lưu và đồng bộ cả hai chỉ số G2.02 & G2.07 cho năm học " + schoolYear + ".");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error saving G2.02/G2.07 manual summary", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu G2.02/G2.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. POST /kpi/g202/save-roster & /kpi/g207/save-roster
    //    Save interactive lecturer checklist from UI and sync both KPIs
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save-roster", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveRosterDetails(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String rawPeriod = req.optString("period", "SCHOOLYEAR_2025-2026");
            String schoolYear = normalizeSchoolYear(req.optString("school_year", rawPeriod));
            if (schoolYear == null) schoolYear = "2025-2026";
            String periodCode = "SCHOOLYEAR_" + schoolYear;
            String activeKpi = normalizeKpiCode(req.optString("kpi_code", "G2.02"));
            Integer uploadedBy = req.has("uploaded_by") && !req.isNull("uploaded_by") ? req.optInt("uploaded_by") : null;
            String notes = req.optString("notes", "");

            JSONArray arr = req.optJSONArray("lecturers");
            if (arr == null || arr.length() == 0) {
                result.put("status", "ERROR");
                result.put("message", "Danh sách giảng viên không được để trống.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String batchId = UUID.randomUUID().toString();
            List<LecturerCertRow> rows = new ArrayList<>();
            int nvspCount = 0;
            int flCount = 0;

            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                LecturerCertRow lr = new LecturerCertRow();
                lr.periodCode = periodCode;
                lr.schoolYear = schoolYear;
                lr.rowOrder = i + 1;
                lr.personnelId = item.optString("personnel_id", "");
                lr.lecturerCode = item.optString("lecturer_code", "");
                lr.lecturerName = item.optString("lecturer_name", "");
                lr.email = item.optString("email", "");
                lr.unitName = item.optString("unit_name", "");
                lr.positionTitle = item.optString("position_title", "Giảng viên");
                lr.hasNvspCert = item.optBoolean("has_nvsp_cert", false);
                lr.nvspCertInfo = item.optString("nvsp_cert_info", "");
                lr.hasFlCert = item.optBoolean("has_fl_cert", false);
                lr.flCertType = item.optString("fl_cert_type", "");
                lr.flCertLevel = item.optString("fl_cert_level", "");
                lr.flCertInfo = item.optString("fl_cert_info", "");
                lr.notes = item.optString("notes", "");
                lr.batchId = batchId;

                if (lr.hasNvspCert) nvspCount++;
                if (lr.hasFlCert) flCount++;
                rows.add(lr);
            }

            int totalLecturers = req.has("total_lecturers_override") && req.optInt("total_lecturers_override", 0) > 0
                    ? req.optInt("total_lecturers_override")
                    : rows.size();

            if (nvspCount > totalLecturers || flCount > totalLecturers) {
                result.put("status", "ERROR");
                result.put("message", "Số GV đạt chứng chỉ vượt quá Tổng số GV (" + totalLecturers + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double nvspRate = Math.round(((double) nvspCount / totalLecturers) * 10000.0) / 100.0;
            double flRate = Math.round(((double) flCount / totalLecturers) * 10000.0) / 100.0;

            jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?", schoolYear);
            insertLecturerDetailsBatch(rows);

            jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_summary WHERE school_year = ?", schoolYear);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g202_g207_summary " +
                "(period_code, school_year, row_order, total_lecturers, nvsp_certified_lecturers, fl_certified_lecturers, " +
                "nvsp_rate, fl_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'ROSTER_SYNC', N'OK', ?, N'Đánh dấu trực tiếp theo GV', ?, ?)",
                periodCode, schoolYear, totalLecturers, nvspCount, flCount,
                BigDecimal.valueOf(nvspRate), BigDecimal.valueOf(flRate),
                notes, uploadedBy, batchId
            );

            String g202Note = String.format(
                "[Danh sách GV G2.02 & G2.07]: Năm học %s có %,d / %,d GV có chứng chỉ NVSP → Tỷ lệ G2.02: %.2f%%.",
                schoolYear, nvspCount, totalLecturers, nvspRate
            );
            syncToKpiDataPoints("G2.02", schoolYear, periodCode, nvspRate, g202Note, "MANUAL_ENTRY");

            String g207Note = String.format(
                "[Danh sách GV G2.02 & G2.07]: Năm học %s có %,d / %,d GV đạt chuẩn ngoại ngữ → Tỷ lệ G2.07: %.2f%%.",
                schoolYear, flCount, totalLecturers, flRate
            );
            syncToKpiDataPoints("G2.07", schoolYear, periodCode, flRate, g207Note, "MANUAL_ENTRY");

            invalidateCacheSafely();

            JSONObject resp = buildDataResponse(periodCode, activeKpi);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã lưu danh sách " + rows.size() + " giảng viên và đồng bộ G2.02 & G2.07.");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error saving G2.02/G2.07 lecturer roster", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu danh sách giảng viên: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 6. DELETE /kpi/g202/data & /kpi/g207/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteCertificateData(@RequestParam("period") String period) {
        JSONObject result = new JSONObject();
        try {
            String schoolYear = normalizeSchoolYear(period);
            if (schoolYear == null) {
                result.put("status", "ERROR");
                result.put("message", "Chu kỳ năm học không hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            int sumDel = jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_summary WHERE school_year = ?", schoolYear);
            int detDel = jdbcTemplate.update("DELETE FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?", schoolYear);
            result.put("status", "SUCCESS");
            result.put("deleted_summary", sumDel);
            result.put("deleted_details", detDel);
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error deleting G2.02/G2.07 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu G2.02/G2.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 1; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = s.getSheetName().toLowerCase();
            if (name.contains("danh sach") || name.contains("giang vien") || name.contains("chi tiet")) {
                return s;
            }
        }
        return null;
    }

    private boolean parseDetailSheet(Sheet sheet, FormulaEvaluator evaluator, String schoolYear,
                                     String batchId, List<LecturerCertRow> outRows) {
        int headerRowIdx = -1;
        int colStt = 0;
        int colCode = 1;
        int colName = 2;
        int colUnit = 3;
        int colPos = 4;
        int colEmail = 5;
        int colNvsp = 6;
        int colNvspInfo = 7;
        int colFl = 8;
        int colFlType = 9;
        int colFlLevel = 10;
        int colFlInfo = 11;
        int colNotes = -1;
        int colPersonnelId = 12;

        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                if (val.contains("họ và tên") || val.contains("mã cán bộ")) {
                    headerRowIdx = r;
                    break;
                }
            }
            if (headerRowIdx >= 0) {
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("stt")) colStt = c;
                    else if (val.contains("mã cán bộ") || val.contains("mã gv")) colCode = c;
                    else if (val.contains("họ và tên") || val.contains("họ tên")) colName = c;
                    else if (val.contains("đơn vị") || val.contains("khoa")) colUnit = c;
                    else if (val.contains("chức danh") || val.contains("chức vụ")) colPos = c;
                    else if (val.contains("email")) colEmail = c;
                    else if (val.contains("có cc nvsp") || val.contains("chứng chỉ nvsp")) colNvsp = c;
                    else if (val.contains("thông tin cc nvsp")) colNvspInfo = c;
                    else if (val.contains("đạt chuẩn nn") || val.contains("đạt chuẩn ngoại ngữ")) colFl = c;
                    else if (val.contains("loại cc")) colFlType = c;
                    else if (val.contains("trình độ") || val.contains("điểm số")) colFlLevel = c;
                    else if (val.contains("cc nn")) colFlInfo = c;
                    else if (val.contains("ghi chú")) colNotes = c;
                    else if (val.contains("id hệ thống") || val.contains("personnel")) colPersonnelId = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        boolean hasAnyCertInput = false;
        String periodCode = "SCHOOLYEAR_" + schoolYear;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String name = getCellString(row.getCell(colName), evaluator);
            String code = getCellString(row.getCell(colCode), evaluator);
            if (name.isEmpty() && code.isEmpty()) continue;

            String nvspRaw = getCellString(row.getCell(colNvsp), evaluator);
            String nvspInfo = getCellString(row.getCell(colNvspInfo), evaluator);
            String flRaw = getCellString(row.getCell(colFl), evaluator);
            String flType = getCellString(row.getCell(colFlType), evaluator);
            String flLevel = getCellString(row.getCell(colFlLevel), evaluator);
            String flInfo = getCellString(row.getCell(colFlInfo), evaluator);

            if (!nvspRaw.isEmpty() || !nvspInfo.isEmpty() || !flRaw.isEmpty() || !flType.isEmpty() || !flLevel.isEmpty() || !flInfo.isEmpty()) {
                hasAnyCertInput = true;
            }

            LecturerCertRow lr = new LecturerCertRow();
            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);
            lr.rowOrder = sttVal != null ? sttVal : (outRows.size() + 1);
            lr.periodCode = periodCode;
            lr.schoolYear = schoolYear;
            lr.personnelId = getCellString(row.getCell(colPersonnelId), evaluator);
            lr.lecturerCode = code;
            lr.lecturerName = name.isEmpty() ? code : name;
            lr.unitName = getCellString(row.getCell(colUnit), evaluator);
            lr.positionTitle = getCellString(row.getCell(colPos), evaluator);
            lr.email = getCellString(row.getCell(colEmail), evaluator);
            lr.hasNvspCert = isAffirmative(nvspRaw) || (nvspRaw.isEmpty() && !nvspInfo.isEmpty());
            lr.nvspCertInfo = nvspInfo;
            lr.hasFlCert = isAffirmative(flRaw) || (flRaw.isEmpty() && (!flType.isEmpty() || !flLevel.isEmpty() || !flInfo.isEmpty()));
            lr.flCertType = flType;
            lr.flCertLevel = flLevel;
            lr.flCertInfo = flInfo;
            lr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            lr.batchId = batchId;
            outRows.add(lr);
        }

        return hasAnyCertInput;
    }

    private boolean isAffirmative(String raw) {
        if (raw == null || raw.trim().isEmpty()) return false;
        String s = raw.trim().toLowerCase();
        if (s.contains("không") || s.contains("chưa") || s.equals("no") || s.equals("0") || s.equals("false")) {
            return false;
        }
        return s.contains("có") || s.contains("đạt") || s.equals("co") || s.equals("dat")
            || s.equals("x") || s.equals("1") || s.equals("yes") || s.equals("true");
    }

    private void insertLecturerDetailsBatch(List<LecturerCertRow> rows) {
        String sql = "INSERT INTO dbo.kpi_g202_g207_lecturer_details " +
                "(period_code, school_year, row_order, personnel_id, lecturer_code, lecturer_name, email, " +
                "unit_name, position_title, has_nvsp_cert, nvsp_cert_info, has_fl_cert, fl_cert_type, fl_cert_level, " +
                "fl_cert_info, notes, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                LecturerCertRow lr = rows.get(i);
                ps.setString(1, lr.periodCode);
                ps.setString(2, lr.schoolYear);
                ps.setInt(3, lr.rowOrder);
                ps.setString(4, lr.personnelId);
                ps.setString(5, lr.lecturerCode);
                ps.setString(6, lr.lecturerName);
                ps.setString(7, lr.email);
                ps.setString(8, lr.unitName);
                ps.setString(9, lr.positionTitle);
                ps.setBoolean(10, lr.hasNvspCert);
                ps.setString(11, lr.nvspCertInfo);
                ps.setBoolean(12, lr.hasFlCert);
                ps.setString(13, lr.flCertType);
                ps.setString(14, lr.flCertLevel);
                ps.setString(15, lr.flCertInfo);
                ps.setString(16, lr.notes);
                ps.setString(17, lr.batchId);
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });
    }

    private JSONObject buildDataResponse(String targetPeriod, String activeKpi) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", activeKpi);
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, total_lecturers, nvsp_certified_lecturers, " +
            "fl_certified_lecturers, nvsp_rate, fl_rate, source_mode, " +
            "validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_g202_g207_summary ORDER BY school_year ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            int total = row.get("total_lecturers") != null ? ((Number) row.get("total_lecturers")).intValue() : 0;
            int nvsp = row.get("nvsp_certified_lecturers") != null ? ((Number) row.get("nvsp_certified_lecturers")).intValue() : 0;
            int fl = row.get("fl_certified_lecturers") != null ? ((Number) row.get("fl_certified_lecturers")).intValue() : 0;
            double nvspRate = row.get("nvsp_rate") != null ? ((Number) row.get("nvsp_rate")).doubleValue() : 0.0;
            double flRate = row.get("fl_rate") != null ? ((Number) row.get("fl_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", sy);
            jo.put("row_order", row.get("row_order"));
            jo.put("total_lecturers", total);
            jo.put("nvsp_certified_lecturers", nvsp);
            jo.put("fl_certified_lecturers", fl);
            jo.put("nvsp_rate", nvspRate);
            jo.put("fl_rate", flRate);
            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod) || targetPeriod.contains(sy)) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : latestRow;
        res.put("rows", rowsArr);

        String targetSchoolYear = selected != null
                ? selected.getString("school_year")
                : (normalizeSchoolYear(targetPeriod) != null ? normalizeSchoolYear(targetPeriod) : "2025-2026");

        if (selected != null) {
            double g202Rate = selected.getDouble("nvsp_rate");
            double g207Rate = selected.getDouble("fl_rate");
            double activeRate = "G2.07".equals(activeKpi) ? g207Rate : g202Rate;

            res.put("active_row", selected);
            res.put("active_school_year", selected.getString("school_year"));
            res.put("active_g202_rate", g202Rate);
            res.put("active_g207_rate", g207Rate);
            res.put("active_rate", activeRate);

            if ("G2.07".equals(activeKpi)) {
                res.put("calc_note", String.format(
                    "[Từ dữ liệu G2.02 & G2.07 - \"%s\"]: Năm học %s có %,d / %,d GV đạt chuẩn ngoại ngữ → Tỷ lệ G2.07: %.2f%%.",
                    selected.optString("file_name", "P. TCCB-LĐ"),
                    selected.getString("school_year"),
                    selected.getInt("fl_certified_lecturers"),
                    selected.getInt("total_lecturers"),
                    g207Rate
                ));
            } else {
                res.put("calc_note", String.format(
                    "[Từ dữ liệu G2.02 & G2.07 - \"%s\"]: Năm học %s có %,d / %,d GV có chứng chỉ NVSP → Tỷ lệ G2.02: %.2f%%.",
                    selected.optString("file_name", "P. TCCB-LĐ"),
                    selected.getString("school_year"),
                    selected.getInt("nvsp_certified_lecturers"),
                    selected.getInt("total_lecturers"),
                    g202Rate
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
            res.put("active_school_year", targetSchoolYear);
        }

        // Load saved lecturer details for targetSchoolYear, or fallback to live personnel roster
        List<Map<String, Object>> savedDetails = jdbcTemplate.queryForList(
            "SELECT id, row_order, personnel_id, lecturer_code, lecturer_name, email, unit_name, position_title, " +
            "has_nvsp_cert, nvsp_cert_info, has_fl_cert, fl_cert_type, fl_cert_level, fl_cert_info, notes " +
            "FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ? ORDER BY row_order ASC, id ASC",
            targetSchoolYear
        );

        JSONArray lecturersArr = new JSONArray();
        Map<String, int[]> unitStats = new LinkedHashMap<>(); // [total, nvsp, fl]
        boolean isLiveRoster = false;

        if (!savedDetails.isEmpty()) {
            for (Map<String, Object> d : savedDetails) {
                boolean hasNvsp = Boolean.TRUE.equals(d.get("has_nvsp_cert")) || "1".equals(String.valueOf(d.get("has_nvsp_cert")));
                boolean hasFl = Boolean.TRUE.equals(d.get("has_fl_cert")) || "1".equals(String.valueOf(d.get("has_fl_cert")));
                String unit = Objects.toString(d.get("unit_name"), "Chưa phân đơn vị");

                JSONObject lj = new JSONObject();
                lj.put("id", d.get("id"));
                lj.put("row_order", d.get("row_order"));
                lj.put("personnel_id", Objects.toString(d.get("personnel_id"), ""));
                lj.put("lecturer_code", Objects.toString(d.get("lecturer_code"), ""));
                lj.put("lecturer_name", Objects.toString(d.get("lecturer_name"), ""));
                lj.put("email", Objects.toString(d.get("email"), ""));
                lj.put("unit_name", unit);
                lj.put("position_title", Objects.toString(d.get("position_title"), ""));
                lj.put("has_nvsp_cert", hasNvsp);
                lj.put("nvsp_cert_info", Objects.toString(d.get("nvsp_cert_info"), ""));
                lj.put("has_fl_cert", hasFl);
                lj.put("fl_cert_type", Objects.toString(d.get("fl_cert_type"), ""));
                lj.put("fl_cert_level", Objects.toString(d.get("fl_cert_level"), ""));
                lj.put("fl_cert_info", Objects.toString(d.get("fl_cert_info"), ""));
                lj.put("notes", Objects.toString(d.get("notes"), ""));
                lecturersArr.put(lj);

                int[] cnt = unitStats.computeIfAbsent(unit, k -> new int[3]);
                cnt[0]++;
                if (hasNvsp) cnt[1]++;
                if (hasFl) cnt[2]++;
            }
        } else {
            isLiveRoster = true;
            List<Map<String, Object>> liveRoster = fetchActiveLecturersFromPersonnel();
            int idx = 1;
            for (Map<String, Object> lec : liveRoster) {
                String unit = Objects.toString(lec.get("unit_name"), "Chưa phân đơn vị");
                JSONObject lj = new JSONObject();
                lj.put("row_order", idx++);
                lj.put("personnel_id", Objects.toString(lec.get("personnel_id"), ""));
                lj.put("lecturer_code", Objects.toString(lec.get("lecturer_code"), ""));
                lj.put("lecturer_name", Objects.toString(lec.get("lecturer_name"), ""));
                lj.put("email", Objects.toString(lec.get("email"), ""));
                lj.put("unit_name", unit);
                lj.put("position_title", Objects.toString(lec.get("position_title"), "Giảng viên"));
                lj.put("has_nvsp_cert", false);
                lj.put("nvsp_cert_info", "");
                lj.put("has_fl_cert", false);
                lj.put("fl_cert_type", "");
                lj.put("fl_cert_level", "");
                lj.put("fl_cert_info", "");
                lj.put("notes", "");
                lecturersArr.put(lj);

                int[] cnt = unitStats.computeIfAbsent(unit, k -> new int[3]);
                cnt[0]++;
            }
        }

        JSONArray unitBreakdownArr = new JSONArray();
        for (Map.Entry<String, int[]> e : unitStats.entrySet()) {
            int[] cnt = e.getValue();
            JSONObject uj = new JSONObject();
            uj.put("unit_name", e.getKey());
            uj.put("total_lecturers", cnt[0]);
            uj.put("nvsp_certified", cnt[1]);
            uj.put("fl_certified", cnt[2]);
            uj.put("nvsp_rate", cnt[0] > 0 ? Math.round(((double) cnt[1] / cnt[0]) * 10000.0) / 100.0 : 0.0);
            uj.put("fl_rate", cnt[0] > 0 ? Math.round(((double) cnt[2] / cnt[0]) * 10000.0) / 100.0 : 0.0);
            unitBreakdownArr.put(uj);
        }

        res.put("lecturers", lecturersArr);
        res.put("is_live_roster", isLiveRoster);
        res.put("personnel_total", fetchActiveLecturersFromPersonnel().size());
        res.put("unit_breakdown", unitBreakdownArr);

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private void syncToKpiDataPoints(String kpiCode, String schoolYear, String periodCode,
                                     double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class, kpiCode
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition {} not found in dbo.kpi_definitions; skipping kpi_data_points sync.", kpiCode);
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + schoolYear + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for {}.", periodCode, kpiCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG202Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG202Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI {} ({}) to kpi_data_points: {}", kpiCode, schoolYear, e.getMessage());
        }
    }

    private void invalidateCacheSafely() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return "";
            return switch (cv.getCellType()) {
                case STRING -> cv.getStringValue().trim();
                case NUMERIC -> {
                    double d = cv.getNumberValue();
                    if (d == Math.floor(d)) yield String.valueOf((long) d);
                    yield String.valueOf(d);
                }
                case BOOLEAN -> String.valueOf(cv.getBooleanValue());
                default -> "";
            };
        } catch (Exception e) {
            return cell.toString().trim();
        }
    }

    private Integer parseNonNegativeInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                if (d < 0) return null;
                return (int) Math.round(d);
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().replaceAll("[,\\s]", "").trim();
                if (s.isEmpty()) return null;
                int v = Integer.parseInt(s);
                return v >= 0 ? v : null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static class CertSummaryRow {
        int rowOrder;
        String schoolYear;
        String periodCode;
        int totalLecturers;
        int nvspCertifiedLecturers;
        int flCertifiedLecturers;
        double nvspRate;
        double flRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class LecturerCertRow {
        int rowOrder;
        String periodCode;
        String schoolYear;
        String personnelId;
        String lecturerCode;
        String lecturerName;
        String email;
        String unitName;
        String positionTitle;
        boolean hasNvspCert;
        String nvspCertInfo;
        boolean hasFlCert;
        String flCertType;
        String flCertLevel;
        String flCertInfo;
        String notes;
        String batchId;
    }
}
