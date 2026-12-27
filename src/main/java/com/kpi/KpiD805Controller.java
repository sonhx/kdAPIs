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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiD805Controller - REST endpoints for KPI D8.05
 * "Tỷ lệ hệ thống dữ liệu có người chịu trách nhiệm" = (Hệ thống có phân quyền / Tổng hệ thống) × 100%
 * Unit: % | Source: IMS | Owner: TT KT&ĐBCLGD | Cycle: Hàng năm
 * Supports both:
 *  - Excel upload with detailed list of data systems & rights assignment status
 *  - Direct manual count entry (assigned_systems / total_systems)
 */
@RestController
@RequestMapping({"/api/kpi/d805", "/kpi/d805"})
public class KpiD805Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD805Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_d805_phan_quyen_he_thong_du_lieu.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_d805_phan_quyen_he_thong_du_lieu_long.xlsx";
    private static final DateTimeFormatter DISPLAY_DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final List<DateTimeFormatter> PARSE_DATE_FMTS = List.of(
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d-M-yyyy"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd"),
        DateTimeFormatter.ofPattern("dd.MM.yyyy"),
        DateTimeFormatter.ofPattern("d.M.yyyy")
    );

    private static final String[][] DEFAULT_PTIT_SYSTEMS = {
        {"SYS-IMS", "Hệ thống Quản lý Thông tin Đảm bảo Chất lượng (QA-IMS)", "Đảm bảo chất lượng (QA/IMS)", "TT KT&ĐBCLGD", "Đã phân quyền", "Quản trị viên hệ thống QA-IMS (TT KT&ĐBCLGD)", "RBAC / SSO (S-Link)"},
        {"SYS-QAD", "Hệ thống Báo cáo KPI & Giám sát Chất lượng (QA-Dashboard)", "Đảm bảo chất lượng (QA/IMS)", "TT KT&ĐBCLGD", "Đã phân quyền", "Quản trị viên KPI & ĐBCL (TT KT&ĐBCLGD)", "RBAC / SSO (S-Link)"},
        {"SYS-QAEX", "Hệ thống Đánh giá ngoài & Thẩm định Chất lượng (QA-EX)", "Đảm bảo chất lượng (QA/IMS)", "TT KT&ĐBCLGD", "Đã phân quyền", "Quản trị viên Kiểm định & ĐGN (TT KT&ĐBCLGD)", "RBAC / SSO (S-Link)"},
        {"SYS-KD", "Hệ thống Quản lý Minh chứng & Tự đánh giá Kiểm định", "Đảm bảo chất lượng (QA/IMS)", "TT KT&ĐBCLGD", "Đã phân quyền", "Chuyên viên phụ trách CSDL Minh chứng (TT KT&ĐBCLGD)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-SLINK", "Hệ thống Đại học số & Định danh tập trung (S-Link / SSO)", "Quản trị & Điều hành", "Trung tâm Dịch vụ số", "Đã phân quyền", "Quản trị viên nền tảng S-Link (TT Dịch vụ số)", "RBAC / SSO (S-Link)"},
        {"SYS-SURVEY", "Hệ thống Khảo sát ý kiến các bên liên quan (S-Link Survey)", "Đảm bảo chất lượng (QA/IMS)", "TT KT&ĐBCLGD", "Đã phân quyền", "Chuyên viên phụ trách Khảo sát (TT KT&ĐBCLGD)", "RBAC / SSO (S-Link)"},
        {"SYS-SIS", "Hệ thống Quản lý Đào tạo & Hồ sơ Sinh viên (SIS / Edusoft)", "Đào tạo & Người học", "Phòng Giáo vụ", "Đã phân quyền", "Quản trị viên CSDL Đào tạo (Phòng Giáo vụ)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-LMS", "Hệ thống Quản lý Học tập trực tuyến (PTIT LMS / Moodle)", "Đào tạo & Người học", "Phòng Giáo vụ", "Đã phân quyền", "Quản trị viên hệ thống LMS (Phòng Giáo vụ)", "RBAC / SSO (S-Link)"},
        {"SYS-ADM", "Hệ thống Quản lý Tuyển sinh trực tuyến (Admissions Portal)", "Đào tạo & Người học", "Phòng Đào tạo", "Đã phân quyền", "Quản trị viên CSDL Tuyển sinh (Phòng Đào tạo)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-EXAM", "Hệ thống Quản lý Khảo thí & Ngân hàng câu hỏi thi", "Đào tạo & Người học", "TT KT&ĐBCLGD", "Đã phân quyền", "Chuyên viên phụ trách Khảo thí (TT KT&ĐBCLGD)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-HRM", "Hệ thống Cơ sở dữ liệu Nhân sự & Cán bộ giảng viên (Personnel DB)", "Quản trị & Điều hành", "Phòng TCCB-LĐ", "Đã phân quyền", "Chuyên viên quản trị CSDL Nhân sự (Phòng TCCB-LĐ)", "RBAC / SSO (S-Link)"},
        {"SYS-KHCN", "Hệ thống Quản lý Khoa học Công nghệ & Công bố Quốc tế", "Nghiên cứu & Thư viện", "Phòng QLKHCN & HTQT", "Đã phân quyền", "Chuyên viên quản trị CSDL KHCN (Phòng QLKHCN & HTQT)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-LIB", "Hệ thống Thư viện số & Kho học liệu điện tử (D-Space / Koha)", "Nghiên cứu & Thư viện", "Trung tâm Thông tin - Thư viện", "Đã phân quyền", "Quản trị viên Thư viện số (TT Thông tin - Thư viện)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-FIN", "Hệ thống Quản lý Tài chính - Kế toán & Học phí", "Quản trị & Điều hành", "Phòng Tài chính - Kế toán", "Đã phân quyền", "Kế toán trưởng / Quản trị phần mềm TCKT (P. TCKT)", "Phân quyền theo vai trò (RBAC)"},
        {"SYS-EOFFICE", "Hệ thống Quản lý Văn bản & Điều hành tác nghiệp (E-Office)", "Quản trị & Điều hành", "Văn phòng Học viện", "Đã phân quyền", "Quản trị viên hệ thống E-Office (Văn phòng Học viện)", "RBAC / SSO (S-Link)"},
        {"SYS-PORTAL", "Cổng thông tin điện tử Học viện (PTIT Portal)", "Hạ tầng & Cổng thông tin", "Trung tâm Dịch vụ số", "Đã phân quyền", "Quản trị viên Cổng thông tin (TT Dịch vụ số)", "Phân quyền quản trị (Admin/Owner)"}
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_d805_data_system_summary and dbo.kpi_d805_data_system_details are managed via migration V67.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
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

        String upper = clean.toUpperCase(Locale.ROOT);
        return new PeriodInfo(upper, clean);
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private String normalizeSystemCategory(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("dao tao") || norm.contains("nguoi hoc") || norm.contains("sinh vien") || norm.contains("lms") || norm.contains("sis")) {
            return "Đào tạo & Người học";
        }
        if (norm.contains("nghien cuu") || norm.contains("thu vien") || norm.contains("khcn")) {
            return "Nghiên cứu & Thư viện";
        }
        if (norm.contains("quan tri") || norm.contains("dieu hanh") || norm.contains("nhan su") || norm.contains("tai chinh")) {
            return "Quản trị & Điều hành";
        }
        if (norm.contains("ha tang") || norm.contains("cong thong tin") || norm.contains("portal")) {
            return "Hạ tầng & Cổng thông tin";
        }
        if (norm.contains("khac") || norm.contains("other")) {
            return "Khác";
        }
        return "Đảm bảo chất lượng (QA/IMS)";
    }

    private boolean parseAssignedStatus(String raw, String responsiblePerson, String decisionNo, LocalDate assignedDate) {
        String norm = normalizeText(raw);
        if (!norm.isEmpty()) {
            if (norm.contains("chua") || norm.equals("khong") || norm.equals("no")
                    || norm.equals("0") || norm.equals("false") || norm.equals("unassigned")) {
                return false;
            }
            if (norm.contains("da phan quyen") || norm.contains("co phan quyen") || norm.equals("co")
                    || norm.equals("yes") || norm.equals("x") || norm.equals("1") || norm.equals("true")
                    || norm.equals("assigned") || norm.contains("hoan thanh") || norm.equals("dat")) {
                return true;
            }
        }
        // Fallback inference if status cell was left blank but responsible person, decision no, or date was provided
        return (responsiblePerson != null && !responsiblePerson.trim().isEmpty())
                || (decisionNo != null && !decisionNo.trim().isEmpty())
                || assignedDate != null;
    }

    private double computeRate(int assigned, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((assigned * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d805/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            boolean useLongForm = LONG_FORM || longForm;
            String targetFilename = useLongForm ? LONG_TEMPLATE_FILENAME : TEMPLATE_FILENAME;
            String profile = useLongForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            byte[] data = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, targetFilename);

            if (data == null) {
                data = useLongForm ? generateFallbackTemplateBytes() : generateShortFallbackTemplateBytes();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading D8.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu tổng hợp KPI D8.05 — TỔNG HỢP HỆ THỐNG DỮ LIỆU PHÂN QUYỀN");
            Row hdr = wsSummary.createRow(3);
            hdr.createCell(0).setCellValue("Năm / Kỳ");
            hdr.createCell(1).setCellValue("Tổng số hệ thống dữ liệu");
            hdr.createCell(2).setCellValue("Số hệ thống có phân quyền");
            Row row5 = wsSummary.createRow(4);
            row5.createCell(0).setCellValue("2026");

            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.05");
            wsGuide.createRow(1).createCell(0).setCellValue("Nhập Năm / Kỳ, Tổng số hệ thống dữ liệu và Số hệ thống có phân quyền trên sheet Tong hop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach he thong du lieu
            XSSFSheet wsDetail = wb.createSheet("Danh sach he thong du lieu");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 10));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI D8.05: DANH SÁCH HỆ THỐNG DỮ LIỆU & PHÂN QUYỀN NGƯỜI CHỊU TRÁCH NHIỆM");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 10));
            wsDetail.createRow(1).createCell(0).setCellValue("Liệt kê toàn bộ hệ thống dữ liệu và đánh dấu trạng thái phân quyền người chịu trách nhiệm (D8.05 = Hệ thống có phân quyền / Tổng hệ thống × 100%).");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ (*)", "Mã hệ thống", "Tên hệ thống dữ liệu (*)",
                "Nhóm hệ thống", "Đơn vị quản lý / Vận hành", "Trạng thái phân quyền (*)",
                "Người chịu trách nhiệm / Quản trị", "Cơ chế / Cấp phân quyền",
                "Số QĐ / Văn bản phân quyền", "Ngày phân quyền / Rà soát"
            };
            for (int i = 0; i < headers.length; i++) {
                hRow.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 1; i <= 60; i++) {
                Row r = wsDetail.createRow(3 + i);
                r.createCell(0).setCellValue(i);
                if (i <= DEFAULT_PTIT_SYSTEMS.length) {
                    String[] s = DEFAULT_PTIT_SYSTEMS[i - 1];
                    r.createCell(1).setCellValue("2026");
                    r.createCell(2).setCellValue(s[0]);
                    r.createCell(3).setCellValue(s[1]);
                    r.createCell(4).setCellValue(s[2]);
                    r.createCell(5).setCellValue(s[3]);
                    r.createCell(6).setCellValue(s[4]);
                    r.createCell(7).setCellValue(s[5]);
                    r.createCell(8).setCellValue(s[6]);
                }
            }

            // Sheet 2: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 5));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP TỶ LỆ HỆ THỐNG DỮ LIỆU CÓ NGƯỜI CHỊU TRÁCH NHIỆM (KPI D8.05)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "STT", "Năm / Kỳ (*)", "Tổng số hệ thống dữ liệu", "Số hệ thống có phân quyền",
                "Số hệ thống chưa phân quyền", "Tỷ lệ D8.05 (%)"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            String[] labels = {"2024", "2025", "2026", "2025-2026"};
            for (int i = 0; i < labels.length; i++) {
                Row r = wsSummary.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(labels[i]);
            }

            // Sheet 3: Huong dan
            XSSFSheet wsInfo = wb.createSheet("Huong dan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI D8.05 – TỶ LỆ HỆ THỐNG DỮ LIỆU CÓ NGƯỜI CHỊU TRÁCH NHIỆM");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d805/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadDataSystemsExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", defaultValue = "SKIP") String duplicateStrategy,
            @RequestParam(value = "shared_denominator", defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", defaultValue = "false") boolean confirmWarnings) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();
        boolean hasExplicitPeriod = period != null && !period.trim().isEmpty();
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        try {
            byte[] fileBytes = file.getBytes();
            Map<String, List<DataSystemDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            Map<String, DataSystemSummaryRow> summaryFromSheet = new LinkedHashMap<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes);
                 Workbook workbook = WorkbookFactory.create(is)) {

                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

                Sheet detailSheet = findDetailSheet(workbook);
                Sheet summarySheet = findSummarySheet(workbook, detailSheet);

                if (detailSheet != null) {
                    parseDetailSheet(detailSheet, evaluator, defaultPeriod, batchId, detailsByPeriod, periodMeta, validationErrors);
                }

                if (!validationErrors.isEmpty()) {
                    result.put("status", "ERROR");
                    result.put("message", String.join(" ", validationErrors.subList(0, Math.min(3, validationErrors.size()))));
                    return ResponseEntity.badRequest().body(result.toString());
                }

                if (summarySheet != null) {
                    parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, summaryFromSheet, periodMeta);
                }
            }

            // Build final summaries: detail rows take priority for any period present in detailSheet
            Map<String, DataSystemSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<DataSystemDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<DataSystemDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty system_code or normalized system_name within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenNames = new HashSet<>();
                List<DataSystemDetailRow> deduped = new ArrayList<>();
                int assignedCount = 0;
                int unassignedCount = 0;

                for (DataSystemDetailRow dr : rawList) {
                    String codeKey = dr.systemCode != null ? dr.systemCode.trim().toUpperCase(Locale.ROOT) : "";
                    String nameKey = normalizeText(dr.systemName);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) continue;
                    } else if (!nameKey.isEmpty()) {
                        if (!seenNames.add(nameKey)) continue;
                    }
                    deduped.add(dr);
                    if (dr.isAssigned) {
                        assignedCount++;
                    } else {
                        unassignedCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                DataSystemSummaryRow sr = new DataSystemSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalSystems = deduped.size();
                sr.assignedSystems = assignedCount;
                sr.unassignedSystems = unassignedCount;
                sr.assignedRate = computeRate(assignedCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                DataSystemSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d hệ thống dữ liệu (%d đã phân quyền, %d chưa phân quyền; tỷ lệ %.2f%%).",
                                sr.totalSystems, sr.assignedSystems, sr.unassignedSystems, sr.assignedRate);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet (with totalSystems > 0)
            for (Map.Entry<String, DataSystemSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                DataSystemSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && candidate.totalSystems > 0) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dữ liệu hệ thống dữ liệu hợp lệ trong tệp Excel. Vui lòng nhập danh sách tại Sheet \"Danh sach he thong du lieu\" hoặc số tổng hợp tại Sheet \"Tong hop\".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> uploadedPeriods = new LinkedHashSet<>();
            uploadedPeriods.addAll(detailsByPeriod.keySet());
            uploadedPeriods.addAll(finalSummaries.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && finalSummaries.size() == 1) {
                Map.Entry<String, DataSystemSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadD805(
                        only.getKey(), only.getValue(), detailsByPeriod.get(only.getKey()),
                        fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                );
            }

            // Persist per period (replace existing records for uploaded periods)
            for (DataSystemSummaryRow sr : finalSummaries.values()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_summary WHERE period_code = ?", sr.periodCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_d805_data_system_summary " +
                    "(period_code, report_period_label, row_order, total_systems, assigned_systems, unassigned_systems, " +
                    " assigned_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder,
                    sr.totalSystems, sr.assignedSystems, sr.unassignedSystems,
                    BigDecimal.valueOf(sr.assignedRate), sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                List<DataSystemDetailRow> pDetails = detailsByPeriod.get(sr.periodCode);
                jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_details WHERE period_code = ?", sr.periodCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    batchInsertDetails(pDetails);
                }

                syncKpiDataPoint(sr.periodCode, sr.reportPeriodLabel, sr.assignedRate, sr.notes, "EXCEL_UPLOAD");
            }

            // Determine active period to return
            String activePeriodCode = finalSummaries.containsKey(defaultPeriod.periodCode)
                    ? defaultPeriod.periodCode
                    : finalSummaries.keySet().iterator().next();
            DataSystemSummaryRow activeSummary = finalSummaries.get(activePeriodCode);

            JSONObject responsePayload = buildDataResponse(activePeriodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("uploaded_periods", finalSummaries.size());
            responsePayload.put("file_name", originalFilename);
            responsePayload.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Chỉ số D8.05 kỳ %s = %d / %d × 100%% = %.2f%% (%d đã phân quyền, %d chưa phân quyền).",
                originalFilename, activeSummary.reportPeriodLabel,
                activeSummary.assignedSystems, activeSummary.totalSystems, activeSummary.assignedRate,
                activeSummary.assignedSystems, activeSummary.unassignedSystems
            ));
            responsePayload.put("message", String.format(
                "Đã tải lên thành công dữ liệu D8.05 cho %d kỳ báo cáo (Kỳ %s: %.2f%% — %d/%d hệ thống có phân quyền).",
                finalSummaries.size(), activeSummary.reportPeriodLabel,
                activeSummary.assignedRate, activeSummary.assignedSystems, activeSummary.totalSystems
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to upload D8.05 data systems Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp Excel D8.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d805/save (Direct manual entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualDataSystems(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pi = normalizePeriod(rawPeriod, null);

            Integer assignedSystems = parseJsonNonNegativeInt(body.get("assigned_systems"));
            Integer totalSystems = parseJsonNonNegativeInt(body.get("total_systems"));

            if (totalSystems == null || totalSystems <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số hệ thống dữ liệu phải là số nguyên lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (assignedSystems == null || assignedSystems < 0) {
                result.put("status", "ERROR");
                result.put("message", "Số hệ thống có phân quyền phải là số nguyên ≥ 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (assignedSystems > totalSystems) {
                result.put("status", "ERROR");
                result.put("message", "Số hệ thống có phân quyền không được lớn hơn Tổng số hệ thống dữ liệu.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int unassignedSystems = totalSystems - assignedSystems;
            double rate = computeRate(assignedSystems, totalSystems);

            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";
            if (notes.isEmpty()) {
                notes = String.format("Nhập trực tiếp: %d/%d hệ thống dữ liệu có phân quyền người chịu trách nhiệm (%.2f%%).",
                        assignedSystems, totalSystems, rate);
            }
            Integer uploadedBy = parseJsonNonNegativeInt(body.get("uploaded_by"));
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_summary WHERE period_code = ?", pi.periodCode);
            jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_details WHERE period_code = ?", pi.periodCode);

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d805_data_system_summary " +
                "(period_code, report_period_label, row_order, total_systems, assigned_systems, unassigned_systems, " +
                " assigned_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, totalSystems, assignedSystems, unassignedSystems,
                BigDecimal.valueOf(rate), notes, uploadedBy, batchId
            );

            syncKpiDataPoint(pi.periodCode, pi.label, rate, notes, "MANUAL_DIRECT");

            JSONObject responsePayload = buildDataResponse(pi.periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("calc_note", String.format(
                "[Nhập trực tiếp]: Chỉ số D8.05 kỳ %s = %d / %d × 100%% = %.2f%%.",
                pi.label, assignedSystems, totalSystems, rate
            ));
            responsePayload.put("message", String.format(
                "Đã lưu thành công dữ liệu D8.05 kỳ %s (%.2f%% — %d/%d hệ thống dữ liệu có phân quyền).",
                pi.label, rate, assignedSystems, totalSystems
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to save manual D8.05 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu D8.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/d805/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getDataSystems(
            @RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo reqPeriod = (period != null && !period.trim().isEmpty())
                    ? normalizePeriod(period, null)
                    : null;
            JSONObject payload = buildDataResponse(reqPeriod != null ? reqPeriod.periodCode : null);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching D8.05 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi truy vấn dữ liệu D8.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/d805/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteDataSystems(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject result = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Thiếu tham số period cần xóa.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            PeriodInfo pi = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("D8.05", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.05", pi.periodCode);
                ensureLegacySeededD805(pi.periodCode);
                batchLedgerService.deleteAllBatches("D8.05", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, actorId, actorName, "Xóa toàn bộ các đợt dữ liệu D8.05 trong kỳ");
                jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_summary WHERE period_code = ? OR report_period_label = ?", pi.periodCode, pi.label);
                if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
                JSONObject payload = buildDataResponse(pi.periodCode);
                payload.put("status", "SUCCESS").put("message", "Đã xóa toàn bộ các đợt dữ liệu D8.05 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(payload.toString());
            }
            int deletedSummary = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_d805_data_system_summary WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );
            int deletedDetails = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_d805_data_system_details WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            JSONObject payload = buildDataResponse(pi.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("deleted_summary", deletedSummary);
            payload.put("deleted_details", deletedDetails);
            payload.put("message", String.format("Đã xóa dữ liệu D8.05 của kỳ %s.", pi.label));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting D8.05 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu D8.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD805(@PathVariable("batchId") String batchId, @RequestParam("period") String period, @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("D8.05", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.05", pi.periodCode);
        ensureLegacySeededD805(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch("D8.05", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null);
        if (outcome.error != null) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesD805(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng." : "Đã xóa đợt dữ liệu và tính lại tỷ lệ D8.05.");
        return ResponseEntity.ok(payload.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD805(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata("D8.05", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
                body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
                body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null);
        if (!ok) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        JSONObject payload = buildDataResponse(pi.periodCode); payload.put("status", "SUCCESS");
        return ResponseEntity.ok(payload.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD805(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("D8.05", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.05", pi.periodCode);
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation("D8.05", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName);
        if (outcome.error != null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesD805(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", "Đã khôi phục thành công dữ liệu D8.05 từ lịch sử.");
        return ResponseEntity.ok(payload.toString());
    }

    private String systemNaturalKey(String code, String name) {
        String c = code != null ? code.trim().toUpperCase(Locale.ROOT) : "";
        if (!c.isEmpty()) return "CODE:" + c;
        String n = normalizeText(name);
        return n.isEmpty() ? "" : ("NAME:" + n);
    }

    private Map<String, Set<String>> loadExistingSystemKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1]; args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, system_code, system_name FROM dbo.kpi_d805_data_system_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = systemNaturalKey(Objects.toString(r.get("system_code"), ""), Objects.toString(r.get("system_name"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) { log.debug("loadExistingSystemKeysByBatch notice: {}", e.getMessage()); }
        return map;
    }

    private void ensureLegacySeededD805(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_systems, assigned_systems, assigned_rate, source_mode, file_name, notes, uploaded_by, batch_id "
                            + "FROM dbo.kpi_d805_data_system_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_systems") instanceof Number ? ((Number) r.get("total_systems")).intValue() : 0;
            int assigned = r.get("assigned_systems") instanceof Number ? ((Number) r.get("assigned_systems")).intValue() : 0;
            double rate = r.get("assigned_rate") instanceof Number ? ((Number) r.get("assigned_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("D8.05", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""), KpiShortFormController.ShortShape.RATIO,
                    (double) assigned, (double) total, rate, Math.max(total, 1), Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"),
                    Objects.toString(r.get("file_name"), null), Objects.toString(r.get("notes"), null),
                    r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededD805 notice: {}", e.getMessage()); }
    }

    private ResponseEntity<String> handleMultiBatchUploadD805(
            String pCode, DataSystemSummaryRow sr, List<DataSystemDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean sharedDenominator, boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("D8.05", pCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.05", pCode);
        ensureLegacySeededD805(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("D8.05", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<DataSystemDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (DataSystemDetailRow d : effectiveDetails) {
                String k = systemNaturalKey(d.systemCode, d.systemName);
                if (!k.isEmpty()) incomingKeys.put(k, d.systemName);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingSystemKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sr.totalSystems, effAssigned = sr.assignedSystems;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<DataSystemDetailRow> filtered = new ArrayList<>();
            int asg = 0;
            for (DataSystemDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(systemNaturalKey(d.systemCode, d.systemName))) {
                    filtered.add(d);
                    if (d.isAssigned) asg++;
                }
            }
            effectiveDetails = filtered; effTotal = filtered.size(); effAssigned = asg;
        }
        double effRate = computeRate(effAssigned, Math.max(effTotal, 1));

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "D8.05"; incoming.periodCode = pCode; incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effAssigned; incoming.denominator = (double) Math.max(effTotal, 1);
        incoming.sharedDenominator = sharedDenominator; incoming.computedValue = effRate;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1); incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId; incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename; incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.notes = sr.notes; incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "hệ thống dữ liệu");
        }
        if (dryRun) return KpiBatchLedgerService.buildPreviewResponse("D8.05", pCode, sr.reportPeriodLabel, "%", batchLedgerService.isPeriodApproved("D8.05", pCode), preview);
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            for (DataSystemDetailRow d : effectiveDetails) d.batchId = committedBatchId;
            batchInsertDetails(effectiveDetails);
        }

        recomputeSummaryFromActiveBatchesD805(pi, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject responsePayload = buildDataResponse(pCode);
        responsePayload.put("status", "SUCCESS").put("operation_id", committed.operationId).put("upload_mode", committed.uploadMode.name())
                .put("active_batch_count", committed.activeBatches.size()).put("file_name", originalFilename)
                .put("message", committed.activeBatches.size() > 1
                        ? String.format("Đã cập nhật Đợt #%d cho D8.05 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                        : String.format("Đã tải lên thành công dữ liệu D8.05 (%.2f%%).", effRate));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(responsePayload.toString());
    }

    private void recomputeSummaryFromActiveBatchesD805(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_d805_data_system_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) return;
        int assigned = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int total = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        int unassigned = Math.max(0, total - assigned);
        double rate = agg.computedValue;
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d hệ thống dữ liệu có phân quyền = %.2f%%).", activeBatches.size(), assigned, total, rate)
                : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d805_data_system_summary " +
                "(period_code, report_period_label, row_order, total_systems, assigned_systems, unassigned_systems, " +
                " assigned_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, total, assigned, unassigned, BigDecimal.valueOf(rate),
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, fileSummary, actorId, latest.batchId
        );
        syncKpiDataPoint(pi.periodCode, pi.label, rate, note, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Response Builder
    // -------------------------------------------------------------------------
    private JSONObject buildDataResponse(String requestedPeriodCode) {
        JSONObject payload = new JSONObject();

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_systems, assigned_systems, " +
            "       unassigned_systems, assigned_rate, source_mode, validation_status, notes, " +
            "       file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_d805_data_system_summary " +
            "ORDER BY report_period_label DESC, period_code DESC, id DESC"
        );

        JSONArray rowsArr = new JSONArray();
        Map<String, Object> activeRowMap = null;

        for (Map<String, Object> r : summaryRows) {
            JSONObject obj = new JSONObject();
            String pCode = String.valueOf(r.get("period_code"));
            obj.put("id", r.get("id"));
            obj.put("period_code", pCode);
            obj.put("report_period_label", r.get("report_period_label"));
            obj.put("row_order", r.get("row_order"));
            obj.put("total_systems", r.get("total_systems"));
            obj.put("assigned_systems", r.get("assigned_systems"));
            obj.put("unassigned_systems", r.get("unassigned_systems"));
            obj.put("assigned_rate", r.get("assigned_rate"));
            obj.put("source_mode", r.get("source_mode"));
            obj.put("validation_status", r.get("validation_status"));
            obj.put("notes", r.get("notes") != null ? r.get("notes") : "");
            obj.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            obj.put("uploaded_at", r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : JSONObject.NULL);
            obj.put("updated_at", r.get("updated_at") != null ? String.valueOf(r.get("updated_at")) : JSONObject.NULL);
            rowsArr.put(obj);

            if (activeRowMap == null && requestedPeriodCode != null && pCode.equalsIgnoreCase(requestedPeriodCode)) {
                activeRowMap = r;
            }
        }

        if (activeRowMap == null && requestedPeriodCode == null && !summaryRows.isEmpty()) {
            activeRowMap = summaryRows.get(0);
        }

        String activePeriodCode = activeRowMap != null
                ? String.valueOf(activeRowMap.get("period_code"))
                : (requestedPeriodCode != null ? requestedPeriodCode : normalizePeriod(null, null).periodCode);

        List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
        if (batchLedgerService != null) {
            if (activeRowMap != null) ensureLegacySeededD805(activePeriodCode);
            activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(payload, "D8.05", activePeriodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        JSONArray detailsArr = new JSONArray();
        if (activeRowMap != null) {
            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            List<Map<String, Object>> detailRows;
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                Object[] args = new Object[activeIds.size() + 1];
                args[0] = activePeriodCode;
                for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, system_code, system_name, system_category, " +
                    "       managing_unit, is_assigned, assignment_status, responsible_person, access_control_mechanism, " +
                    "       decision_no, assigned_date, notes " +
                    "FROM dbo.kpi_d805_data_system_details " +
                    "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") " +
                    "ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, system_code, system_name, system_category, " +
                    "       managing_unit, is_assigned, assignment_status, responsible_person, access_control_mechanism, " +
                    "       decision_no, assigned_date, notes " +
                    "FROM dbo.kpi_d805_data_system_details " +
                    "WHERE period_code = ? " +
                    "ORDER BY row_order ASC, id ASC",
                    activePeriodCode
                );
            }

            for (Map<String, Object> d : detailRows) {
                JSONObject dobj = new JSONObject();
                dobj.put("id", d.get("id"));
                dobj.put("period_code", d.get("period_code"));
                dobj.put("report_period_label", d.get("report_period_label"));
                dobj.put("row_order", d.get("row_order"));
                dobj.put("system_code", d.get("system_code") != null ? d.get("system_code") : "");
                dobj.put("system_name", d.get("system_name") != null ? d.get("system_name") : "");
                dobj.put("system_category", d.get("system_category") != null ? d.get("system_category") : "Đảm bảo chất lượng (QA/IMS)");
                dobj.put("managing_unit", d.get("managing_unit") != null ? d.get("managing_unit") : "");
                Object isAssignedObj = d.get("is_assigned");
                boolean isAssigned = (isAssignedObj instanceof Boolean)
                        ? (Boolean) isAssignedObj
                        : (isAssignedObj instanceof Number && ((Number) isAssignedObj).intValue() != 0);
                dobj.put("is_assigned", isAssigned);
                dobj.put("assignment_status", d.get("assignment_status") != null ? d.get("assignment_status") : (isAssigned ? "ASSIGNED" : "UNASSIGNED"));
                dobj.put("responsible_person", d.get("responsible_person") != null ? d.get("responsible_person") : "");
                dobj.put("access_control_mechanism", d.get("access_control_mechanism") != null ? d.get("access_control_mechanism") : "");
                dobj.put("decision_no", d.get("decision_no") != null ? d.get("decision_no") : "");
                dobj.put("assigned_date", formatSqlDate(d.get("assigned_date")));
                dobj.put("notes", d.get("notes") != null ? d.get("notes") : "");
                detailsArr.put(dobj);
            }
        }

        payload.put("has_data", activeRowMap != null);
        payload.put("active_period", activePeriodCode);
        payload.put("active_report_label", activeRowMap != null
                ? activeRowMap.get("report_period_label")
                : normalizePeriod(activePeriodCode, null).label);
        payload.put("active_value", activeRowMap != null ? activeRowMap.get("assigned_rate") : JSONObject.NULL);

        if (activeRowMap != null) {
            JSONObject activeObj = new JSONObject();
            activeObj.put("id", activeRowMap.get("id"));
            activeObj.put("period_code", activeRowMap.get("period_code"));
            activeObj.put("report_period_label", activeRowMap.get("report_period_label"));
            activeObj.put("total_systems", activeRowMap.get("total_systems"));
            activeObj.put("assigned_systems", activeRowMap.get("assigned_systems"));
            activeObj.put("unassigned_systems", activeRowMap.get("unassigned_systems"));
            activeObj.put("assigned_rate", activeRowMap.get("assigned_rate"));
            activeObj.put("source_mode", activeRowMap.get("source_mode"));
            activeObj.put("notes", activeRowMap.get("notes") != null ? activeRowMap.get("notes") : "");
            activeObj.put("file_name", activeRowMap.get("file_name") != null ? activeRowMap.get("file_name") : JSONObject.NULL);
            activeObj.put("updated_at", activeRowMap.get("updated_at") != null ? String.valueOf(activeRowMap.get("updated_at")) : JSONObject.NULL);
            payload.put("active_row", activeObj);
        } else {
            payload.put("active_row", JSONObject.NULL);
        }

        payload.put("rows", rowsArr);
        payload.put("details", detailsArr);
        return payload;
    }

    private String formatSqlDate(Object val) {
        if (val == null) return "";
        if (val instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().format(DISPLAY_DATE_FMT);
        }
        if (val instanceof LocalDate ld) {
            return ld.format(DISPLAY_DATE_FMT);
        }
        String s = String.valueOf(val).trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10)).format(DISPLAY_DATE_FMT);
            } catch (Exception ignore) {}
        }
        return s;
    }

    // -------------------------------------------------------------------------
    // Sheet Detection & Parsing
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan") || name.contains("huongdan") || name.contains("guide") || name.contains("tong hop") || name.contains("summary")) {
                continue;
            }
            if (name.contains("danh sach") || name.contains("he thong") || name.contains("du lieu") || name.contains("ims")) {
                return s;
            }
        }
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (!name.contains("huong dan") && !name.contains("huongdan") && !name.contains("guide") && !name.contains("tong hop") && !name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook workbook, Sheet detailSheet) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            if (s == detailSheet) continue;
            String name = normalizeText(s.getSheetName());
            if (name.contains("tong hop") || name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private void parseDetailSheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String batchId,
            Map<String, List<DataSystemDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colPeriod = 1, colCode = 2, colName = 3, colCategory = 4, colUnit = 5;
        int colStatus = 6, colPerson = 7, colMechanism = 8, colDecision = 9, colDate = 10, colNotes = -1;

        int maxScan = Math.min(12, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasSystemName = false;
            boolean hasStatus = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.isEmpty()) continue;
                if (txt.contains("ten he thong") || txt.contains("he thong du lieu")) {
                    hasSystemName = true;
                    colName = c;
                } else if (txt.contains("nam") || txt.contains("ky")) {
                    colPeriod = c;
                } else if (txt.contains("ma he thong") || txt.equals("ma ht")) {
                    colCode = c;
                } else if (txt.contains("nhom he thong") || txt.contains("loai he thong")) {
                    colCategory = c;
                } else if (txt.contains("don vi quan ly") || txt.contains("van hanh") || txt.contains("don vi chu tri")) {
                    colUnit = c;
                } else if (txt.contains("nguoi chiu trach nhiem") || txt.contains("nguoi phu trach") || txt.contains("quan tri")) {
                    colPerson = c;
                } else if (txt.contains("co che") || txt.contains("cap phan quyen")) {
                    colMechanism = c;
                } else if (txt.contains("so qd") || txt.contains("van ban")) {
                    colDecision = c;
                } else if (txt.contains("ngay phan quyen") || txt.contains("ra soat") || txt.contains("ngay")) {
                    colDate = c;
                } else if (txt.contains("trang thai") || txt.contains("phan quyen")) {
                    hasStatus = true;
                    colStatus = c;
                } else if (txt.contains("ghi chu")) {
                    colNotes = c;
                }
            }
            if (hasSystemName && hasStatus) {
                headerRowIdx = r;
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3; // Default Row 4 (0-based 3)
        }

        int orderCounter = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String systemName = getCellString(row.getCell(colName), evaluator);
            String systemCode = getCellString(row.getCell(colCode), evaluator);
            String statusStr = getCellString(row.getCell(colStatus), evaluator);

            // Skip blank template rows
            if (systemName.isEmpty() && systemCode.isEmpty() && statusStr.isEmpty()) {
                continue;
            }

            if (systemName.isEmpty()) {
                validationErrors.add("Dòng " + (r + 1) + ": Thiếu Tên hệ thống dữ liệu.");
                continue;
            }

            String periodRaw = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = normalizePeriod(periodRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            String responsiblePerson = getCellString(row.getCell(colPerson), evaluator);
            String decisionNo = getCellString(row.getCell(colDecision), evaluator);
            LocalDate assignedDate = parseLocalDate(row.getCell(colDate), evaluator);
            boolean isAssigned = parseAssignedStatus(statusStr, responsiblePerson, decisionNo, assignedDate);

            DataSystemDetailRow dr = new DataSystemDetailRow();
            dr.rowOrder = orderCounter++;
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.systemCode = systemCode;
            dr.systemName = systemName;
            dr.systemCategory = normalizeSystemCategory(getCellString(row.getCell(colCategory), evaluator));
            dr.managingUnit = getCellString(row.getCell(colUnit), evaluator);
            dr.isAssigned = isAssigned;
            dr.assignmentStatus = isAssigned ? "ASSIGNED" : "UNASSIGNED";
            dr.responsiblePerson = responsiblePerson;
            dr.accessControlMechanism = getCellString(row.getCell(colMechanism), evaluator);
            dr.decisionNo = decisionNo;
            dr.assignedDate = assignedDate;
            dr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            dr.batchId = batchId;

            detailsByPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(dr);
        }
    }

    private void parseSummarySheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String fileName,
            String batchId,
            Map<String, DataSystemSummaryRow> outMap,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = 3;
        int colPeriod = 1, colTotal = 2, colAssigned = 3, colUnassigned = 4, colNotes = -1;

        int maxScan = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTotal = false;
            boolean hasAssigned = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("nam") || txt.contains("ky")) {
                    colPeriod = c;
                } else if (txt.contains("tong so")) {
                    colTotal = c;
                    hasTotal = true;
                } else if (txt.contains("co phan quyen") || txt.contains("da phan quyen")) {
                    colAssigned = c;
                    hasAssigned = true;
                } else if (txt.contains("chua phan quyen")) {
                    colUnassigned = c;
                } else if (txt.contains("ghi chu")) {
                    colNotes = c;
                }
            }
            if (hasTotal && hasAssigned) {
                headerRowIdx = r;
                break;
            }
        }

        int orderIdx = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String pRaw = getCellString(row.getCell(colPeriod), evaluator);
            Integer total = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer assigned = parseNonNegativeInt(row.getCell(colAssigned), evaluator);
            if (pRaw.isEmpty() && total == null && assigned == null) continue;
            if (total == null || total <= 0) continue;

            int assignedCount = assigned != null ? Math.min(assigned, total) : 0;
            Integer unassignedParsed = parseNonNegativeInt(row.getCell(colUnassigned), evaluator);
            int unassignedCount = (unassignedParsed != null) ? Math.max(0, total - assignedCount) : Math.max(0, total - assignedCount);

            PeriodInfo pi = normalizePeriod(pRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            DataSystemSummaryRow sr = new DataSystemSummaryRow();
            sr.rowOrder = orderIdx++;
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalSystems = total;
            sr.assignedSystems = assignedCount;
            sr.unassignedSystems = unassignedCount;
            sr.assignedRate = computeRate(assignedCount, total);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            sr.fileName = fileName;
            sr.batchId = batchId;

            outMap.put(pi.periodCode, sr);
        }
    }

    private void batchInsertDetails(List<DataSystemDetailRow> details) {
        String sql =
            "INSERT INTO dbo.kpi_d805_data_system_details " +
            "(period_code, report_period_label, row_order, system_code, system_name, system_category, " +
            " managing_unit, is_assigned, assignment_status, responsible_person, access_control_mechanism, " +
            " decision_no, assigned_date, notes, batch_id, uploaded_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";

        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                DataSystemDetailRow dr = details.get(i);
                ps.setString(1, dr.periodCode);
                ps.setString(2, dr.reportPeriodLabel);
                ps.setInt(3, dr.rowOrder);
                setNullableString(ps, 4, dr.systemCode);
                ps.setString(5, dr.systemName);
                ps.setString(6, dr.systemCategory);
                setNullableString(ps, 7, dr.managingUnit);
                ps.setBoolean(8, dr.isAssigned);
                ps.setString(9, dr.assignmentStatus);
                setNullableString(ps, 10, dr.responsiblePerson);
                setNullableString(ps, 11, dr.accessControlMechanism);
                setNullableString(ps, 12, dr.decisionNo);
                if (dr.assignedDate != null) {
                    ps.setDate(13, Date.valueOf(dr.assignedDate));
                } else {
                    ps.setNull(13, Types.DATE);
                }
                setNullableString(ps, 14, dr.notes);
                ps.setString(15, dr.batchId);
            }

            @Override
            public int getBatchSize() {
                return details.size();
            }
        });
    }

    private void syncKpiDataPoint(String periodCode, String reportLabel, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.05' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition D8.05 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + reportLabel + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for D8.05.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD805Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD805Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI D8.05 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------
    private void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.trim().isEmpty()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val.trim());
        }
    }

    private Integer parseJsonNonNegativeInt(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) {
            int v = n.intValue();
            return v >= 0 ? v : null;
        }
        try {
            String s = String.valueOf(val).replaceAll("[,\\s]", "").trim();
            if (s.isEmpty()) return null;
            int v = Integer.parseInt(s);
            return v >= 0 ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private LocalDate parseLocalDate(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double num = cv.getNumberValue();
                if (DateUtil.isValidExcelDate(num) && num >= 20000) {
                    return DateUtil.getLocalDateTime(num).toLocalDate();
                }
                return null;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().trim();
                if (s.isEmpty()) return null;
                if (s.length() > 10 && (s.charAt(10) == 'T' || s.charAt(10) == ' ')) {
                    s = s.substring(0, 10);
                }
                for (DateTimeFormatter fmt : PARSE_DATE_FMTS) {
                    try {
                        return LocalDate.parse(s, fmt);
                    } catch (Exception ignore) {}
                }
            }
        } catch (Exception e) {
            log.debug("Could not parse date cell: {}", e.getMessage());
        }
        return null;
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                LocalDate ld = cell.getLocalDateTimeCellValue().toLocalDate();
                return ld.format(DISPLAY_DATE_FMT);
            }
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

    private static class DataSystemSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalSystems;
        int assignedSystems;
        int unassignedSystems;
        double assignedRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class DataSystemDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String systemCode;
        String systemName;
        String systemCategory;
        String managingUnit;
        boolean isAssigned;
        String assignmentStatus;
        String responsiblePerson;
        String accessControlMechanism;
        String decisionNo;
        LocalDate assignedDate;
        String notes;
        String batchId;
    }
}
