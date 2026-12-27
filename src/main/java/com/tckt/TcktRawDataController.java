package com.tckt;

import org.apache.poi.ss.usermodel.*;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import com.kpi.KpiBatchLedgerService;
import com.kpi.KpiPeriodValidationHelper;
import com.kpi.KpiShortFormController;
import com.kpi.KpiSourcePrecedenceService;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping({"/api/tckt/raw-data", "/tckt/raw-data", "/api/tckt"})
public class TcktRawDataController {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    private static final String CANONICAL_TCKT_KPI = "Q7.02";

    private int resolveReportingYear(Integer year, String period) {
        if (period != null && !period.isBlank()) {
            Matcher m = Pattern.compile("(20\\d{2})").matcher(period);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        return year != null ? year : 2026;
    }

    private String toAnnualPeriodCode(int year) {
        return "ANNUAL_" + year;
    }

    /**
     * GET /api/tckt/raw-data/template or /api/tckt/template
     * Downloads the standard Excel template containing 'KetQuaThuChi' (5 indicators with BVH, BVS & Toàn Học viện) and 'Huongdan' sheet.
     */
    @GetMapping({"/template", "/download-template"})
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx",
                "e:/eclipse-workspace/qa-ims/public/templates/mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx",
                "src/main/resources/templates/mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx",
                "src/main/resources/static/templates/mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx"
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * GET /api/tckt/raw-data/latest?year=2026
     * Fetches the latest raw financial record for the given year, including BVH, BVS and Toàn Học viện figures.
     */
    @GetMapping({"/latest", "/data"})
    public ResponseEntity<String> getLatestRawData(
            @RequestParam(value = "year", required = false) Integer year,
            @RequestParam(value = "period", required = false) String period) {
        try {
            Integer resolvedYear = (year != null || (period != null && !period.isBlank())) ? resolveReportingYear(year, period) : null;
            JSONObject res = buildLatestResponse(resolvedYear);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(err.toString());
        }
    }

    private JSONObject buildLatestResponse(Integer year) {
        List<Map<String, Object>> rows = (year != null)
            ? jdbcTemplate.queryForList(
                "SELECT TOP 1 * FROM tckt_raw_financial_data WHERE reporting_year = ? AND is_deleted = 0 ORDER BY id DESC", year)
            : jdbcTemplate.queryForList(
                "SELECT TOP 1 * FROM tckt_raw_financial_data WHERE is_deleted = 0 ORDER BY id DESC");

        JSONObject res = new JSONObject();
        int effectiveYear = year != null ? year : 2026;
        if (!rows.isEmpty()) {
            Map<String, Object> row = rows.get(0);
            if (row.get("reporting_year") instanceof Number) {
                effectiveYear = ((Number) row.get("reporting_year")).intValue();
            }
            JSONObject data = buildRawDataJsonObject(row);
            res.put("status", "SUCCESS");
            res.put("data", data);
        } else {
            res.put("status", "EMPTY");
            res.put("data", JSONObject.NULL);
        }
        String periodCode = toAnnualPeriodCode(effectiveYear);
        res.put("active_period", periodCode);
        if (batchLedgerService != null) {
            ensureLegacySeededTckt(effectiveYear);
            batchLedgerService.appendBatchFieldsToDataResponse(res, CANONICAL_TCKT_KPI, periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }
        return res;
    }

    /**
     * POST /api/tckt/raw-data/save
     * Saves or updates financial figures (BVH, BVS, Toàn Học viện) and auto-syncs the 4 target KPIs (N3.04, Q7.02, Q7.03, Q7.07).
     */
    @PostMapping("/save")
    public ResponseEntity<String> saveRawData(@RequestBody String bodyStr) {
        try {
            JSONObject body = new JSONObject(bodyStr);
            int reportingYear = body.optInt("reportingYear", 2026);

            // 1. Tổng doanh thu (Mẫu số chung)
            Double totalRevenueBvh = optDouble(body, "totalRevenueBvh", "tongDoanhThuBvh");
            Double totalRevenueBvs = optDouble(body, "totalRevenueBvs", "tongDoanhThuBvs");
            Double totalRevenue = optDouble(body, "totalRevenue", "tongDoanhThu");
            if (totalRevenue == null && (totalRevenueBvh != null || totalRevenueBvs != null)) {
                totalRevenue = (totalRevenueBvh != null ? totalRevenueBvh : 0.0) + (totalRevenueBvs != null ? totalRevenueBvs : 0.0);
            }

            // 2. Doanh thu từ hoạt động chuyển giao (Tử số N3.04)
            Double transferRevenueBvh = optDouble(body, "transferRevenueBvh", "doanhThuChuyenGiaoBvh");
            Double transferRevenueBvs = optDouble(body, "transferRevenueBvs", "doanhThuChuyenGiaoBvs");
            Double transferRevenue = optDouble(body, "transferRevenue", "doanhThuChuyenGiao", "consultingNetworkingExpenditure");
            if (transferRevenue == null && (transferRevenueBvh != null || transferRevenueBvs != null)) {
                transferRevenue = (transferRevenueBvh != null ? transferRevenueBvh : 0.0) + (transferRevenueBvs != null ? transferRevenueBvs : 0.0);
            }

            // 3. Chi cho đào tạo (Tử số Q7.02)
            Double trainingExpenditureBvh = optDouble(body, "trainingExpenditureBvh", "chiDaoTaoBvh");
            Double trainingExpenditureBvs = optDouble(body, "trainingExpenditureBvs", "chiDaoTaoBvs");
            Double trainingExpenditure = optDouble(body, "trainingExpenditure", "chiDaoTao");
            if (trainingExpenditure == null && (trainingExpenditureBvh != null || trainingExpenditureBvs != null)) {
                trainingExpenditure = (trainingExpenditureBvh != null ? trainingExpenditureBvh : 0.0) + (trainingExpenditureBvs != null ? trainingExpenditureBvs : 0.0);
            }

            // 4. Chi cho NCKH (Tử số Q7.03)
            Double researchExpenditureBvh = optDouble(body, "researchExpenditureBvh", "chiNckhBvh");
            Double researchExpenditureBvs = optDouble(body, "researchExpenditureBvs", "chiNckhBvs");
            Double researchExpenditure = optDouble(body, "researchExpenditure", "chiNckh", "serviceActivityExpenditure");
            if (researchExpenditure == null && (researchExpenditureBvh != null || researchExpenditureBvs != null)) {
                researchExpenditure = (researchExpenditureBvh != null ? researchExpenditureBvh : 0.0) + (researchExpenditureBvs != null ? researchExpenditureBvs : 0.0);
            }

            // 5. Thu ngoài ngân sách (Tử số Q7.07)
            Double nonBudgetRevenueBvh = optDouble(body, "nonBudgetRevenueBvh", "thuNgoaiNganSachBvh");
            Double nonBudgetRevenueBvs = optDouble(body, "nonBudgetRevenueBvs", "thuNgoaiNganSachBvs");
            Double nonBudgetRevenue = optDouble(body, "nonBudgetRevenue", "thuNgoaiNganSach", "serviceActivityRevenue");
            if (nonBudgetRevenue == null && (nonBudgetRevenueBvh != null || nonBudgetRevenueBvs != null)) {
                nonBudgetRevenue = (nonBudgetRevenueBvh != null ? nonBudgetRevenueBvh : 0.0) + (nonBudgetRevenueBvs != null ? nonBudgetRevenueBvs : 0.0);
            }

            String unit = body.optString("unit", "tỷ VNĐ");
            String submittedBy = body.optString("submittedBy", "TCKT");
            String notes = body.optString("notes", null);
            String evidenceLink = body.optString("evidenceLink", null);
            String evidenceFileName = body.optString("evidenceFileName", null);
            String tableValuesJson = (body.has("tableValues") && !body.isNull("tableValues"))
                ? body.getJSONObject("tableValues").toString() : null;

            String sql = "INSERT INTO tckt_raw_financial_data (" +
                "reporting_year, target_total_revenue, total_revenue, " +
                "total_revenue_bvh, total_revenue_bvs, " +
                "transfer_revenue, transfer_revenue_bvh, transfer_revenue_bvs, " +
                "training_expenditure, training_expenditure_bvh, training_expenditure_bvs, " +
                "research_expenditure, research_expenditure_bvh, research_expenditure_bvs, " +
                "non_budget_revenue, non_budget_revenue_bvh, non_budget_revenue_bvs, " +
                "service_activity_revenue, service_activity_expenditure, consulting_networking_expenditure, " +
                "unit, submitted_by, table_values_json, notes, evidence_link, evidence_file_name, is_deleted" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)";

            jdbcTemplate.update(sql,
                reportingYear, totalRevenue, totalRevenue,
                totalRevenueBvh, totalRevenueBvs,
                transferRevenue, transferRevenueBvh, transferRevenueBvs,
                trainingExpenditure, trainingExpenditureBvh, trainingExpenditureBvs,
                researchExpenditure, researchExpenditureBvh, researchExpenditureBvs,
                nonBudgetRevenue, nonBudgetRevenueBvh, nonBudgetRevenueBvs,
                nonBudgetRevenue, researchExpenditure, transferRevenue,
                unit, submittedBy, tableValuesJson, notes, evidenceLink, evidenceFileName
            );

            // Auto-calculate percentage rates & sync to kpi_data_points & kpi_value_versions for the whole institute
            syncCalculatedKpisToDatabase(reportingYear, totalRevenue, trainingExpenditure,
                researchExpenditure, transferRevenue, nonBudgetRevenue,
                totalRevenueBvh, totalRevenueBvs,
                trainingExpenditureBvh, trainingExpenditureBvs,
                researchExpenditureBvh, researchExpenditureBvs,
                transferRevenueBvh, transferRevenueBvs,
                nonBudgetRevenueBvh, nonBudgetRevenueBvs,
                submittedBy);

            JSONObject res = new JSONObject();
            res.put("status", "SUCCESS");
            res.put("message", "Đã lưu số liệu tài chính BVH, BVS và Toàn Học viện, đồng bộ kết quả KPI thành công.");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(err.toString());
        }
    }

    /**
     * POST /api/tckt/raw-data/upload
     * Uploads an Excel file containing BVH, BVS and Toàn Học viện columns,
     * parses values, persists to DB, and auto-syncs calculated KPI percentage values.
     */
    @PostMapping(value = "/upload", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadRawDataFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "year", required = false) Integer yearParam,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "unit", required = false, defaultValue = "tỷ VNĐ") String unit,
            @RequestParam(value = "submittedBy", required = false, defaultValue = "TCKT") String submittedBy,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {

        int year = resolveReportingYear(yearParam, period);

        if (file == null || file.isEmpty()) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Tệp đính kèm không hợp lệ hoặc rỗng.");
            return ResponseEntity.badRequest().body(err.toString());
        }

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể đọc tệp tải lên: " + e.getMessage());
            return ResponseEntity.badRequest().body(err.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            // Locate data sheet (ignore sheets whose name contains 'huong' or 'guide')
            Sheet dataSheet = null;
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                String sheetName = workbook.getSheetName(i).trim().toLowerCase();
                if (!sheetName.contains("huong") && !sheetName.contains("guide") && !sheetName.contains("hướng")) {
                    dataSheet = workbook.getSheetAt(i);
                    break;
                }
            }
            if (dataSheet == null) {
                dataSheet = workbook.getSheetAt(0);
            }

            DataFormatter formatter = new DataFormatter();

            // Extract unit and report year from metadata rows (e.g. Row 3 or 4) if present
            Set<String> fileYears = new LinkedHashSet<>();
            Pattern yearPattern = Pattern.compile("(20\\d{2})");
            for (int r = 0; r <= Math.min(8, dataSheet.getLastRowNum()); r++) {
                Row metaRow = dataSheet.getRow(r);
                if (metaRow == null) continue;
                for (int c = 0; c < metaRow.getLastCellNum(); c++) {
                    String rawCell = formatter.formatCellValue(metaRow.getCell(c)).trim();
                    String cellText = rawCell.toLowerCase();
                    if (cellText.contains("đơn vị tính") || cellText.contains("don vi tinh")) {
                        if (c + 1 < metaRow.getLastCellNum()) {
                            String metaUnit = formatter.formatCellValue(metaRow.getCell(c + 1)).trim();
                            if (!metaUnit.isEmpty()) {
                                unit = metaUnit;
                            }
                        }
                    }
                    if (cellText.contains("năm báo cáo") || cellText.contains("nam bao cao")) {
                        Matcher sameMatcher = yearPattern.matcher(rawCell);
                        if (sameMatcher.find()) {
                            fileYears.add("ANNUAL_" + sameMatcher.group(1));
                        } else if (c + 1 < metaRow.getLastCellNum()) {
                            String nextCell = formatter.formatCellValue(metaRow.getCell(c + 1)).trim();
                            Matcher nextMatcher = yearPattern.matcher(nextCell);
                            if (nextMatcher.find()) {
                                fileYears.add("ANNUAL_" + nextMatcher.group(1));
                            }
                        }
                    }
                }
            }

            if (!fileYears.isEmpty()) {
                String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle("ANNUAL_" + year, fileYears);
                if (periodMismatchErr != null) {
                    JSONObject err = new JSONObject();
                    err.put("status", "ERROR");
                    err.put("message", periodMismatchErr);
                    return ResponseEntity.badRequest().body(err.toString());
                }
            }

            Double totalRevenueBvh = null, totalRevenueBvs = null, totalRevenue = null;
            Double transferRevenueBvh = null, transferRevenueBvs = null, transferRevenue = null;
            Double trainingExpenditureBvh = null, trainingExpenditureBvs = null, trainingExpenditure = null;
            Double researchExpenditureBvh = null, researchExpenditureBvs = null, researchExpenditure = null;
            Double nonBudgetRevenueBvh = null, nonBudgetRevenueBvs = null, nonBudgetRevenue = null;

            for (Row row : dataSheet) {
                if (row == null) continue;
                String label = formatter.formatCellValue(row.getCell(1)).trim().toLowerCase();
                if (label.isEmpty()) label = formatter.formatCellValue(row.getCell(0)).trim().toLowerCase();

                // Extract cells: Col 2 (BVH), Col 3 (BVS), Col 4 (Toàn Học viện)
                Double c2Val = getNumericCellValue(row.getCell(2), formatter);
                Double c3Val = getNumericCellValue(row.getCell(3), formatter);
                Double c4Val = getNumericCellValue(row.getCell(4), formatter);

                // If c4Val (Toàn Học viện) is null but c2 and c3 are given, sum them
                if (c4Val == null && (c2Val != null || c3Val != null)) {
                    c4Val = (c2Val != null ? c2Val : 0.0) + (c3Val != null ? c3Val : 0.0);
                }

                // If only 1 number was provided in the row (e.g., old single-column template)
                if (c2Val == null && c3Val == null && c4Val == null) {
                    for (int c = row.getLastCellNum() - 1; c >= 2; c--) {
                        Double val = getNumericCellValue(row.getCell(c), formatter);
                        if (val != null) {
                            c4Val = val;
                            break;
                        }
                    }
                }

                if (c4Val != null || c2Val != null || c3Val != null) {
                    if (label.contains("tổng doanh thu") || label.contains("tong doanh thu") || label.contains("tổng thu") || label.contains("tong thu")) {
                        totalRevenueBvh = c2Val;
                        totalRevenueBvs = c3Val;
                        totalRevenue = c4Val;
                    } else if (label.contains("chuyển giao") || label.contains("chuyen giao")) {
                        transferRevenueBvh = c2Val;
                        transferRevenueBvs = c3Val;
                        transferRevenue = c4Val;
                    } else if (label.contains("đào tạo") || label.contains("dao tao")) {
                        trainingExpenditureBvh = c2Val;
                        trainingExpenditureBvs = c3Val;
                        trainingExpenditure = c4Val;
                    } else if (label.contains("nckh") || label.contains("khoa học") || label.contains("nghiên cứu")) {
                        researchExpenditureBvh = c2Val;
                        researchExpenditureBvs = c3Val;
                        researchExpenditure = c4Val;
                    } else if (label.contains("ngoài ngân sách") || label.contains("thu ngoài") || label.contains("ngoai ngan sach") || label.contains("dịch vụ")) {
                        nonBudgetRevenueBvh = c2Val;
                        nonBudgetRevenueBvs = c3Val;
                        nonBudgetRevenue = c4Val;
                    }
                }
            }

            if (totalRevenue == null || totalRevenue <= 0) {
                JSONObject err = new JSONObject();
                err.put("status", "ERROR");
                err.put("message", "Tệp Excel không chứa giá trị 'Tổng doanh thu' hợp lệ (> 0).");
                return ResponseEntity.badRequest().body(err.toString());
            }

            if (batchLedgerService != null) {
                String periodCode = toAnnualPeriodCode(year);
                JSONObject metrics = new JSONObject();
                metrics.put("totalRevenue", totalRevenue);
                metrics.put("totalRevenueBvh", totalRevenueBvh != null ? totalRevenueBvh : JSONObject.NULL);
                metrics.put("totalRevenueBvs", totalRevenueBvs != null ? totalRevenueBvs : JSONObject.NULL);
                metrics.put("transferRevenue", transferRevenue != null ? transferRevenue : JSONObject.NULL);
                metrics.put("transferRevenueBvh", transferRevenueBvh != null ? transferRevenueBvh : JSONObject.NULL);
                metrics.put("transferRevenueBvs", transferRevenueBvs != null ? transferRevenueBvs : JSONObject.NULL);
                metrics.put("trainingExpenditure", trainingExpenditure != null ? trainingExpenditure : JSONObject.NULL);
                metrics.put("trainingExpenditureBvh", trainingExpenditureBvh != null ? trainingExpenditureBvh : JSONObject.NULL);
                metrics.put("trainingExpenditureBvs", trainingExpenditureBvs != null ? trainingExpenditureBvs : JSONObject.NULL);
                metrics.put("researchExpenditure", researchExpenditure != null ? researchExpenditure : JSONObject.NULL);
                metrics.put("researchExpenditureBvh", researchExpenditureBvh != null ? researchExpenditureBvh : JSONObject.NULL);
                metrics.put("researchExpenditureBvs", researchExpenditureBvs != null ? researchExpenditureBvs : JSONObject.NULL);
                metrics.put("nonBudgetRevenue", nonBudgetRevenue != null ? nonBudgetRevenue : JSONObject.NULL);
                metrics.put("nonBudgetRevenueBvh", nonBudgetRevenueBvh != null ? nonBudgetRevenueBvh : JSONObject.NULL);
                metrics.put("nonBudgetRevenueBvs", nonBudgetRevenueBvs != null ? nonBudgetRevenueBvs : JSONObject.NULL);
                metrics.put("unit", unit);

                double previewNum = trainingExpenditure != null ? trainingExpenditure : (transferRevenue != null ? transferRevenue : 0.0);
                double previewRate = Math.round((previewNum / totalRevenue * 100.0) * 100.0) / 100.0;

                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = CANONICAL_TCKT_KPI;
                incoming.periodCode = periodCode;
                incoming.reportPeriodLabel = "Năm " + year;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = previewNum;
                incoming.denominator = totalRevenue;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = previewRate;
                incoming.rowCount = 5;
                incoming.metricsJson = metrics.toString();
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "mau_n304_q702_q703_q707_ket_qua_thu_chi.xlsx";
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName != null ? uploadedByName : submittedBy;

                final String finalSubmittedBy = uploadedByName != null ? uploadedByName : submittedBy;
                final String finalUnit = unit;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededTckt(year),
                    committed -> recomputeTcktFromActiveBatches(year, committed.activeBatches, finalUnit, finalSubmittedBy),
                    () -> {
                        JSONObject latest = buildLatestResponse(year);
                        if (latest.has("data") && !latest.isNull("data")) {
                            latest.getJSONObject("data").put("fileName", incoming.fileName);
                        }
                        return latest;
                    });
            }

            String sql = "INSERT INTO tckt_raw_financial_data (" +
                "reporting_year, target_total_revenue, total_revenue, " +
                "total_revenue_bvh, total_revenue_bvs, " +
                "transfer_revenue, transfer_revenue_bvh, transfer_revenue_bvs, " +
                "training_expenditure, training_expenditure_bvh, training_expenditure_bvs, " +
                "research_expenditure, research_expenditure_bvh, research_expenditure_bvs, " +
                "non_budget_revenue, non_budget_revenue_bvh, non_budget_revenue_bvs, " +
                "service_activity_revenue, service_activity_expenditure, consulting_networking_expenditure, " +
                "unit, submitted_by, is_deleted" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)";

            jdbcTemplate.update(sql,
                year, totalRevenue, totalRevenue,
                totalRevenueBvh, totalRevenueBvs,
                transferRevenue, transferRevenueBvh, transferRevenueBvs,
                trainingExpenditure, trainingExpenditureBvh, trainingExpenditureBvs,
                researchExpenditure, researchExpenditureBvh, researchExpenditureBvs,
                nonBudgetRevenue, nonBudgetRevenueBvh, nonBudgetRevenueBvs,
                nonBudgetRevenue, researchExpenditure, transferRevenue,
                unit, submittedBy
            );

            // Auto-calculate percentage rates & sync to kpi_data_points & kpi_value_versions for the whole institute
            syncCalculatedKpisToDatabase(year, totalRevenue, trainingExpenditure,
                researchExpenditure, transferRevenue, nonBudgetRevenue,
                totalRevenueBvh, totalRevenueBvs,
                trainingExpenditureBvh, trainingExpenditureBvs,
                researchExpenditureBvh, researchExpenditureBvs,
                transferRevenueBvh, transferRevenueBvs,
                nonBudgetRevenueBvh, nonBudgetRevenueBvs,
                submittedBy);

            // Fetch the inserted record to return updated payload
            List<Map<String, Object>> latestRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 * FROM tckt_raw_financial_data WHERE reporting_year = ? AND is_deleted = 0 ORDER BY id DESC",
                year
            );

            JSONObject res = new JSONObject();
            res.put("status", "SUCCESS");
            res.put("message", "Đã tải lên tệp Excel (BVH, BVS & Toàn Học viện), tính toán số liệu và đồng bộ 4 chỉ số KPI thành công.");

            if (!latestRows.isEmpty()) {
                JSONObject dataObj = buildRawDataJsonObject(latestRows.get(0));
                dataObj.put("fileName", file.getOriginalFilename());
                res.put("data", dataObj);
            } else {
                res.put("data", JSONObject.NULL);
            }

            return ResponseEntity.ok(res.toString());

        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi khi xử lý tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(err.toString());
        }
    }

    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteTcktData(
            @RequestParam(value = "year", required = false) Integer yearParam,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        int year = resolveReportingYear(yearParam, period);
        String p = toAnnualPeriodCode(year);
        if (batchLedgerService != null) {
            return batchLedgerService.executeDeleteAllBatches(CANONICAL_TCKT_KPI, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededTckt(year),
                () -> jdbcTemplate.update("UPDATE tckt_raw_financial_data SET is_deleted = 1 WHERE reporting_year = ? AND is_deleted = 0", year),
                () -> buildLatestResponse(year));
        }
        int deleted = jdbcTemplate.update("UPDATE tckt_raw_financial_data SET is_deleted = 1 WHERE reporting_year = ? AND is_deleted = 0", year);
        return ResponseEntity.ok(new JSONObject().put("status", "SUCCESS").put("deleted", deleted).toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchTckt(@PathVariable("batchId") String batchId,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "year", required = false) Integer yearParam,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        int year = resolveReportingYear(yearParam, period);
        String p = toAnnualPeriodCode(year);
        return batchLedgerService.executeDeleteSingleBatch(CANONICAL_TCKT_KPI, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, () -> ensureLegacySeededTckt(year),
            outcome -> recomputeTcktFromActiveBatches(year, outcome.activeBatches, "tỷ VNĐ", actorName != null ? actorName : "TCKT"),
            () -> buildLatestResponse(year));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchTckt(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        int year = resolveReportingYear(body != null && body.get("year") instanceof Number ? ((Number) body.get("year")).intValue() : null,
            body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        String p = toAnnualPeriodCode(year);
        return batchLedgerService.executeRenameBatch(CANONICAL_TCKT_KPI, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildLatestResponse(year));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchTckt(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        int year = resolveReportingYear(body != null && body.get("year") instanceof Number ? ((Number) body.get("year")).intValue() : null,
            body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        String p = toAnnualPeriodCode(year);
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : "TCKT";
        return batchLedgerService.executeRestoreBatch(CANONICAL_TCKT_KPI, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, body,
            outcome -> recomputeTcktFromActiveBatches(year, outcome.activeBatches, "tỷ VNĐ", actorName),
            () -> buildLatestResponse(year));
    }

    private void ensureLegacySeededTckt(int year) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 * FROM tckt_raw_financial_data WHERE reporting_year = ? AND is_deleted = 0 ORDER BY id DESC", year);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            Double tot = toDoubleObj(r.get("total_revenue"));
            if (tot == null || tot <= 0) return;
            Double train = toDoubleObj(r.get("training_expenditure"));
            Double transfer = toDoubleObj(r.get("transfer_revenue") != null ? r.get("transfer_revenue") : r.get("consulting_networking_expenditure"));
            Double research = toDoubleObj(r.get("research_expenditure") != null ? r.get("research_expenditure") : r.get("service_activity_expenditure"));
            Double nonBud = toDoubleObj(r.get("non_budget_revenue") != null ? r.get("non_budget_revenue") : r.get("service_activity_revenue"));
            JSONObject metrics = new JSONObject();
            metrics.put("totalRevenue", tot);
            metrics.put("totalRevenueBvh", r.get("total_revenue_bvh") != null ? toDoubleObj(r.get("total_revenue_bvh")) : JSONObject.NULL);
            metrics.put("totalRevenueBvs", r.get("total_revenue_bvs") != null ? toDoubleObj(r.get("total_revenue_bvs")) : JSONObject.NULL);
            metrics.put("transferRevenue", transfer != null ? transfer : JSONObject.NULL);
            metrics.put("transferRevenueBvh", r.get("transfer_revenue_bvh") != null ? toDoubleObj(r.get("transfer_revenue_bvh")) : JSONObject.NULL);
            metrics.put("transferRevenueBvs", r.get("transfer_revenue_bvs") != null ? toDoubleObj(r.get("transfer_revenue_bvs")) : JSONObject.NULL);
            metrics.put("trainingExpenditure", train != null ? train : JSONObject.NULL);
            metrics.put("trainingExpenditureBvh", r.get("training_expenditure_bvh") != null ? toDoubleObj(r.get("training_expenditure_bvh")) : JSONObject.NULL);
            metrics.put("trainingExpenditureBvs", r.get("training_expenditure_bvs") != null ? toDoubleObj(r.get("training_expenditure_bvs")) : JSONObject.NULL);
            metrics.put("researchExpenditure", research != null ? research : JSONObject.NULL);
            metrics.put("researchExpenditureBvh", r.get("research_expenditure_bvh") != null ? toDoubleObj(r.get("research_expenditure_bvh")) : JSONObject.NULL);
            metrics.put("researchExpenditureBvs", r.get("research_expenditure_bvs") != null ? toDoubleObj(r.get("research_expenditure_bvs")) : JSONObject.NULL);
            metrics.put("nonBudgetRevenue", nonBud != null ? nonBud : JSONObject.NULL);
            metrics.put("nonBudgetRevenueBvh", r.get("non_budget_revenue_bvh") != null ? toDoubleObj(r.get("non_budget_revenue_bvh")) : JSONObject.NULL);
            metrics.put("nonBudgetRevenueBvs", r.get("non_budget_revenue_bvs") != null ? toDoubleObj(r.get("non_budget_revenue_bvs")) : JSONObject.NULL);
            metrics.put("unit", Objects.toString(r.get("unit"), "tỷ VNĐ"));

            double num = train != null ? train : 0.0;
            double rate = Math.round((num / tot * 100.0) * 100.0) / 100.0;
            String periodCode = toAnnualPeriodCode(year);
            batchLedgerService.ensureLegacyRosterSeeded(CANONICAL_TCKT_KPI, periodCode, "Năm " + year,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, "LEGACY_TCKT_" + year + "_" + r.get("id"),
                KpiShortFormController.ShortShape.RATIO, num, tot, rate, 5,
                "EXCEL_UPLOAD", Objects.toString(r.get("evidence_file_name"), null),
                Objects.toString(r.get("notes"), null), null);
            jdbcTemplate.update(
                "UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = ? AND period_code = ? AND input_profile = ? AND metrics_json IS NULL",
                metrics.toString(), CANONICAL_TCKT_KPI, periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        } catch (Exception e) { /* ignore legacy seed issues */ }
    }

    private void recomputeTcktFromActiveBatches(int year, List<KpiBatchLedgerService.BatchRecord> activeBatches, String fallbackUnit, String submittedBy) {
        jdbcTemplate.update("UPDATE tckt_raw_financial_data SET is_deleted = 1 WHERE reporting_year = ? AND is_deleted = 0", year);
        if (activeBatches == null || activeBatches.isEmpty()) {
            return;
        }
        double totalRev = 0.0;
        Double totalRevBvh = null, totalRevBvs = null;
        Double transferRev = null, transferRevBvh = null, transferRevBvs = null;
        Double trainingExp = null, trainingExpBvh = null, trainingExpBvs = null;
        Double researchExp = null, researchExpBvh = null, researchExpBvs = null;
        Double nonBudgetRev = null, nonBudgetRevBvh = null, nonBudgetRevBvs = null;
        boolean usesSharedDen = false;
        Double latestSharedTotalRev = null, latestSharedTotalRevBvh = null, latestSharedTotalRevBvs = null;
        String unit = fallbackUnit != null ? fallbackUnit : "tỷ VNĐ";

        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.sharedDenominator) usesSharedDen = true;
            if (b.metricsJson != null && !b.metricsJson.isBlank()) {
                try {
                    JSONObject m = new JSONObject(b.metricsJson);
                    Double tr = optDouble(m, "totalRevenue");
                    Double trBvh = optDouble(m, "totalRevenueBvh");
                    Double trBvs = optDouble(m, "totalRevenueBvs");
                    if (tr != null) { totalRev += tr; latestSharedTotalRev = tr; }
                    if (trBvh != null) { totalRevBvh = addNullable(totalRevBvh, trBvh); latestSharedTotalRevBvh = trBvh; }
                    if (trBvs != null) { totalRevBvs = addNullable(totalRevBvs, trBvs); latestSharedTotalRevBvs = trBvs; }
                    transferRev = addNullable(transferRev, optDouble(m, "transferRevenue"));
                    transferRevBvh = addNullable(transferRevBvh, optDouble(m, "transferRevenueBvh"));
                    transferRevBvs = addNullable(transferRevBvs, optDouble(m, "transferRevenueBvs"));
                    trainingExp = addNullable(trainingExp, optDouble(m, "trainingExpenditure"));
                    trainingExpBvh = addNullable(trainingExpBvh, optDouble(m, "trainingExpenditureBvh"));
                    trainingExpBvs = addNullable(trainingExpBvs, optDouble(m, "trainingExpenditureBvs"));
                    researchExp = addNullable(researchExp, optDouble(m, "researchExpenditure"));
                    researchExpBvh = addNullable(researchExpBvh, optDouble(m, "researchExpenditureBvh"));
                    researchExpBvs = addNullable(researchExpBvs, optDouble(m, "researchExpenditureBvs"));
                    nonBudgetRev = addNullable(nonBudgetRev, optDouble(m, "nonBudgetRevenue"));
                    nonBudgetRevBvh = addNullable(nonBudgetRevBvh, optDouble(m, "nonBudgetRevenueBvh"));
                    nonBudgetRevBvs = addNullable(nonBudgetRevBvs, optDouble(m, "nonBudgetRevenueBvs"));
                    if (m.has("unit") && !m.isNull("unit") && !m.optString("unit", "").isBlank()) {
                        unit = m.optString("unit", unit);
                    }
                    continue;
                } catch (Exception ignored) {}
            }
            if (b.denominator != null) { totalRev += b.denominator; latestSharedTotalRev = b.denominator; }
            if (b.numerator != null) { trainingExp = addNullable(trainingExp, b.numerator); }
        }

        double effectiveTotalRev = (usesSharedDen && latestSharedTotalRev != null) ? latestSharedTotalRev : totalRev;
        Double effectiveTotalRevBvh = (usesSharedDen && latestSharedTotalRevBvh != null) ? latestSharedTotalRevBvh : totalRevBvh;
        Double effectiveTotalRevBvs = (usesSharedDen && latestSharedTotalRevBvs != null) ? latestSharedTotalRevBvs : totalRevBvs;
        if (effectiveTotalRev <= 0) return;

        String sql = "INSERT INTO tckt_raw_financial_data (" +
            "reporting_year, target_total_revenue, total_revenue, " +
            "total_revenue_bvh, total_revenue_bvs, " +
            "transfer_revenue, transfer_revenue_bvh, transfer_revenue_bvs, " +
            "training_expenditure, training_expenditure_bvh, training_expenditure_bvs, " +
            "research_expenditure, research_expenditure_bvh, research_expenditure_bvs, " +
            "non_budget_revenue, non_budget_revenue_bvh, non_budget_revenue_bvs, " +
            "service_activity_revenue, service_activity_expenditure, consulting_networking_expenditure, " +
            "unit, submitted_by, is_deleted" +
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)";

        jdbcTemplate.update(sql,
            year, effectiveTotalRev, effectiveTotalRev,
            effectiveTotalRevBvh, effectiveTotalRevBvs,
            transferRev, transferRevBvh, transferRevBvs,
            trainingExp, trainingExpBvh, trainingExpBvs,
            researchExp, researchExpBvh, researchExpBvs,
            nonBudgetRev, nonBudgetRevBvh, nonBudgetRevBvs,
            nonBudgetRev, researchExp, transferRev,
            unit, submittedBy != null ? submittedBy : "TCKT"
        );

        syncCalculatedKpisToDatabase(year, effectiveTotalRev, trainingExp,
            researchExp, transferRev, nonBudgetRev,
            effectiveTotalRevBvh, effectiveTotalRevBvs,
            trainingExpBvh, trainingExpBvs,
            researchExpBvh, researchExpBvs,
            transferRevBvh, transferRevBvs,
            nonBudgetRevBvh, nonBudgetRevBvs,
            submittedBy != null ? submittedBy : "TCKT");
    }

    private Double addNullable(Double acc, Double delta) {
        if (delta == null) return acc;
        return (acc != null ? acc : 0.0) + delta;
    }

    private Double toDoubleObj(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : null;
    }

    private Double getNumericCellValue(Cell cell, DataFormatter formatter) {
        if (cell == null) return null;
        if (cell.getCellType() == CellType.NUMERIC) {
            return cell.getNumericCellValue();
        } else if (cell.getCellType() == CellType.FORMULA) {
            try {
                return cell.getNumericCellValue();
            } catch (Exception ignored) {
                String sVal = formatter.formatCellValue(cell).replaceAll("[^0-9.]", "");
                if (!sVal.isEmpty()) {
                    try { return Double.parseDouble(sVal); } catch (Exception e) { return null; }
                }
            }
        } else {
            String sVal = formatter.formatCellValue(cell).replaceAll("[^0-9.]", "");
            if (!sVal.isEmpty()) {
                try { return Double.parseDouble(sVal); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private Double optDouble(JSONObject obj, String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                try {
                    return obj.getDouble(k);
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    /**
     * Helper method to construct JSON response with BVH, BVS and Toàn Học viện financial figures.
     */
    private JSONObject buildRawDataJsonObject(Map<String, Object> row) {
        JSONObject data = new JSONObject();
        data.put("id", row.get("id"));
        data.put("reportingYear", row.get("reporting_year"));
        data.put("targetTotalRevenue", row.get("target_total_revenue"));

        // 1. Tổng doanh thu
        data.put("totalRevenueBvh", row.get("total_revenue_bvh"));
        data.put("totalRevenueBvs", row.get("total_revenue_bvs"));
        data.put("totalRevenue", row.get("total_revenue"));

        // 2. Doanh thu từ hoạt động chuyển giao (N3.04)
        Object tr = row.get("transfer_revenue");
        if (tr == null) tr = row.get("consulting_networking_expenditure");
        data.put("transferRevenue", tr);
        data.put("transferRevenueBvh", row.get("transfer_revenue_bvh"));
        data.put("transferRevenueBvs", row.get("transfer_revenue_bvs"));
        data.put("consultingNetworkingExpenditure", tr);

        // 3. Chi cho đào tạo (Q7.02)
        data.put("trainingExpenditure", row.get("training_expenditure"));
        data.put("trainingExpenditureBvh", row.get("training_expenditure_bvh"));
        data.put("trainingExpenditureBvs", row.get("training_expenditure_bvs"));

        // 4. Chi cho NCKH (Q7.03)
        Object re = row.get("research_expenditure");
        if (re == null) re = row.get("service_activity_expenditure");
        data.put("researchExpenditure", re);
        data.put("researchExpenditureBvh", row.get("research_expenditure_bvh"));
        data.put("researchExpenditureBvs", row.get("research_expenditure_bvs"));
        data.put("serviceActivityExpenditure", re);

        // 5. Thu ngoài ngân sách (Q7.07)
        Object nb = row.get("non_budget_revenue");
        if (nb == null) nb = row.get("service_activity_revenue");
        data.put("nonBudgetRevenue", nb);
        data.put("nonBudgetRevenueBvh", row.get("non_budget_revenue_bvh"));
        data.put("nonBudgetRevenueBvs", row.get("non_budget_revenue_bvs"));
        data.put("serviceActivityRevenue", nb);

        data.put("unit", row.get("unit") != null ? row.get("unit") : "tỷ VNĐ");
        data.put("notes", row.get("notes"));
        data.put("evidenceLink", row.get("evidence_link"));
        data.put("evidenceFileName", row.get("evidence_file_name"));
        data.put("submittedBy", row.get("submitted_by"));
        data.put("createdAt", row.get("created_at") != null ? row.get("created_at").toString() : null);

        // Build clean tableValues representation for UI
        JSONObject tv = new JSONObject();
        tv.put("totalRevenue", new JSONObject()
            .put("bvh", row.get("total_revenue_bvh"))
            .put("bvs", row.get("total_revenue_bvs"))
            .put("total", row.get("total_revenue")));
        tv.put("transferRevenue", new JSONObject()
            .put("bvh", row.get("transfer_revenue_bvh"))
            .put("bvs", row.get("transfer_revenue_bvs"))
            .put("total", tr));
        tv.put("trainingExpenditure", new JSONObject()
            .put("bvh", row.get("training_expenditure_bvh"))
            .put("bvs", row.get("training_expenditure_bvs"))
            .put("total", row.get("training_expenditure")));
        tv.put("researchExpenditure", new JSONObject()
            .put("bvh", row.get("research_expenditure_bvh"))
            .put("bvs", row.get("research_expenditure_bvs"))
            .put("total", re));
        tv.put("nonBudgetRevenue", new JSONObject()
            .put("bvh", row.get("non_budget_revenue_bvh"))
            .put("bvs", row.get("non_budget_revenue_bvs"))
            .put("total", nb));
        data.put("tableValues", tv);

        return data;
    }

    /**
     * Helper method to calculate target KPIs (N3.04, Q7.02, Q7.03, Q7.07) for the whole institute from raw data
     * and auto-sync results into kpi_data_points and kpi_value_versions.
     */
    private void syncCalculatedKpisToDatabase(
            int year,
            Double totalRevenue,
            Double trainingExpenditure,
            Double researchExpenditure,
            Double transferRevenue,
            Double nonBudgetRevenue,
            Double totalRevenueBvh, Double totalRevenueBvs,
            Double trainingExpenditureBvh, Double trainingExpenditureBvs,
            Double researchExpenditureBvh, Double researchExpenditureBvs,
            Double transferRevenueBvh, Double transferRevenueBvs,
            Double nonBudgetRevenueBvh, Double nonBudgetRevenueBvs,
            String submittedBy) {

        if (totalRevenue == null || totalRevenue <= 0) {
            return;
        }

        Map<String, Object[]> calculatedKpis = new HashMap<>();

        if (transferRevenue != null) {
            calculatedKpis.put("N3.04", new Object[]{
                Math.round((transferRevenue / totalRevenue * 100.0) * 100.0) / 100.0,
                "Doanh thu từ hoạt động chuyển giao", transferRevenue,
                transferRevenueBvh, transferRevenueBvs
            });
        }
        if (trainingExpenditure != null) {
            calculatedKpis.put("Q7.02", new Object[]{
                Math.round((trainingExpenditure / totalRevenue * 100.0) * 100.0) / 100.0,
                "Chi cho đào tạo", trainingExpenditure,
                trainingExpenditureBvh, trainingExpenditureBvs
            });
        }
        if (researchExpenditure != null) {
            calculatedKpis.put("Q7.03", new Object[]{
                Math.round((researchExpenditure / totalRevenue * 100.0) * 100.0) / 100.0,
                "Chi cho NCKH", researchExpenditure,
                researchExpenditureBvh, researchExpenditureBvs
            });
        }
        if (nonBudgetRevenue != null) {
            calculatedKpis.put("Q7.07", new Object[]{
                Math.round((nonBudgetRevenue / totalRevenue * 100.0) * 100.0) / 100.0,
                "Thu ngoài ngân sách", nonBudgetRevenue,
                nonBudgetRevenueBvh, nonBudgetRevenueBvs
            });
        }

        for (Map.Entry<String, Object[]> entry : calculatedKpis.entrySet()) {
            String kpiCode = entry.getKey();
            Double actualValue = (Double) entry.getValue()[0];
            String numeratorName = (String) entry.getValue()[1];
            Double numeratorValue = (Double) entry.getValue()[2];
            Double numBvh = (Double) entry.getValue()[3];
            Double numBvs = (Double) entry.getValue()[4];

            try {
                // 1. Find kpi_id from kpi_definitions
                List<Map<String, Object>> kpiDefs = jdbcTemplate.queryForList(
                    "SELECT TOP 1 kpi_id FROM kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    kpiCode
                );
                if (kpiDefs.isEmpty()) continue;
                int kpiId = (int) kpiDefs.get(0).get("kpi_id");

                StringBuilder notesBuilder = new StringBuilder();
                notesBuilder.append(String.format("[P. TCKT Toàn Học viện]: Tổng doanh thu = %,.2f, %s = %,.2f (Tỷ lệ = %.2f%%).",
                    totalRevenue, numeratorName, numeratorValue, actualValue));
                if (numBvh != null && numBvs != null) {
                    notesBuilder.append(String.format(" [Cơ sở: BVH = %,.2f; BVS = %,.2f].", numBvh, numBvs));
                }
                String notes = notesBuilder.toString();

                // 2. Lookup existing kpi_data_points row (respecting period manual lock)
                List<Map<String, Object>> dpRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 data_id, is_auto_locked FROM kpi_data_points WHERE kpi_id = ? ORDER BY data_id DESC",
                    kpiId
                );

                int dataId;
                if (!dpRows.isEmpty()) {
                    dataId = (int) dpRows.get(0).get("data_id");
                    boolean isLocked = dpRows.get(0).get("is_auto_locked") != null &&
                            (Boolean.TRUE.equals(dpRows.get(0).get("is_auto_locked")) || "1".equals(dpRows.get(0).get("is_auto_locked").toString()));
                    if (!isLocked) {
                        String updateDpSql = "UPDATE kpi_data_points SET " +
                            "actual_value = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', " +
                            "updated_by_system = 'TcktRawDataController', updated_at = SYSDATETIME() " +
                            "WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)";
                        jdbcTemplate.update(updateDpSql, actualValue, notes, dataId);
                    }
                } else {
                    String insertDpSql = "INSERT INTO kpi_data_points (" +
                        "kpi_id, period_id, actual_value, target, status_id, notes, " +
                        "entry_source, updated_by_system, is_auto_locked, updated_at" +
                        ") VALUES (?, 1, ?, 0.0, 5, ?, 'AUTOMATED_SYNC', 'TcktRawDataController', 0, SYSDATETIME())";
                    jdbcTemplate.update(insertDpSql, kpiId, actualValue, notes);

                    dataId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 data_id FROM kpi_data_points WHERE kpi_id = ? ORDER BY data_id DESC",
                        Integer.class, kpiId
                    );
                }

                // 3. Insert audit entry into kpi_value_versions
                int nextVersionNum = jdbcTemplate.queryForObject(
                    "SELECT ISNULL(MAX(version_number), 0) + 1 FROM kpi_value_versions WHERE data_id = ?",
                    Integer.class, dataId
                );

                String versionSql = "INSERT INTO kpi_value_versions (" +
                    "data_id, actual_value, notes, updated_at, updated_by, " +
                    "change_type, version_number, entry_source, updated_by_system" +
                    ") VALUES (?, ?, ?, SYSDATETIME(), ?, 'AUTOMATED_UPDATE', ?, 'AUTOMATED_SYNC', 'TcktRawDataController')";

                jdbcTemplate.update(versionSql, dataId, actualValue, notes, submittedBy, nextVersionNum);

            } catch (Exception e) {
                System.err.println("Error auto-syncing KPI " + kpiCode + " to kpi_data_points: " + e.getMessage());
            }
        }
    }
}
