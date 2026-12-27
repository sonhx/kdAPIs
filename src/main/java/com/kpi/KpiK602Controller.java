package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiK602Controller - REST endpoints for KPI K6.02
 * "Ty le CTDT co doi sanh benchmarking" (Standard: QS Asia University Rankings, extensible)
 */
@RestController
@RequestMapping({"/api/kpi/k602", "/kpi/k602"})
public class KpiK602Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiK602Controller.class);

    private static final String[] VALID_BENCHMARK_TYPES = {
        "QS Asia University Rankings"
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_k602_benchmarking_data and indexes are established in database migrations.
        // Startup DDL execution bypassed to prevent database lock contention.
    }

    // Helper to normalize period string
    private String normalizePeriod(String period) {
        if (period == null || period.trim().isEmpty()) {
            return "SCHOOLYEAR_2025-2026";
        }
        String clean = period.trim();
        Matcher mSy = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(clean);
        if (mSy.find()) {
            return "SCHOOLYEAR_" + mSy.group(1) + "-" + mSy.group(2);
        }
        Matcher mYr = Pattern.compile("(20\\d\\d)").matcher(clean);
        if (mYr.find()) {
            return "ANNUAL_" + mYr.group(1);
        }
        return clean;
    }

    private static boolean hasOtherStandard(String std) {
        if (std == null || std.trim().isEmpty()) return false;
        String[] tokens = std.split("[,;+/]+");
        for (String t : tokens) {
            String up = t.trim().toUpperCase();
            if (!up.isEmpty() && !up.contains("QS")) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/k602/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            List<Map<String, Object>> programs = jdbcTemplate.queryForList(
                "SELECT id, code, name FROM training_programs ORDER BY code, name"
            );

            try (XSSFWorkbook workbook = new XSSFWorkbook()) {

                // Instructions sheet
                XSSFSheet infoSheet = workbook.createSheet("Huong dan");
                infoSheet.setColumnWidth(0, 15000);
                String[] instructions = {
                    "HUONG DAN SU DUNG FILE MAU K6.02 - TY LE CTDT CO DOI SANH BENCHMARKING",
                    "",
                    "1. Sheet 'Danh sach CTDT' chua danh sach 51 chuong trinh dao tao lay tu he thong.",
                    "2. Cot A (Ma CT) va Cot B (Ten CTDT): KHONG CHINH SUA.",
                    "3. Cot C (Tieu chuan doi sanh): Nhap tieu chuan doi sanh da thuc hien:",
                    "   - Tieu chuan mac dinh: 'QS Asia University Rankings'.",
                    "   - De trong neu chuong trinh chua thuc hien doi sanh benchmarking.",
                    "   - Co the chon tu danh sach hop chon hoac nhap them tieu chuan khac (neu co).",
                    "4. Luu file va tai len he thong qua chuc nang Nhap tu Excel tren trang KPI.",
                    "",
                    "KPI K6.02 = (So CTDT co hoat dong doi sanh) / (Tong so CTDT) x 100%"
                };
                for (int i = 0; i < instructions.length; i++) {
                    Row r = infoSheet.createRow(i);
                    Cell c = r.createCell(0);
                    c.setCellValue(instructions[i]);
                }

                // Data sheet
                XSSFSheet dataSheet = workbook.createSheet("Danh sach CTDT");
                dataSheet.setColumnWidth(0, 4500);
                dataSheet.setColumnWidth(1, 16000);
                dataSheet.setColumnWidth(2, 9000);

                // Header style
                XSSFCellStyle headerStyle = workbook.createCellStyle();
                XSSFFont headerFont = workbook.createFont();
                headerFont.setBold(true);
                headerFont.setFontHeightInPoints((short) 11);
                headerFont.setColor(IndexedColors.WHITE.getIndex());
                headerStyle.setFont(headerFont);
                headerStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte)30, (byte)64, (byte)175}, null));
                headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
                headerStyle.setAlignment(HorizontalAlignment.CENTER);
                headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
                headerStyle.setBorderBottom(BorderStyle.THIN);
                headerStyle.setBorderRight(BorderStyle.THIN);

                // Locked column style
                XSSFCellStyle lockedStyle = workbook.createCellStyle();
                lockedStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte)241, (byte)245, (byte)249}, null));
                lockedStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
                lockedStyle.setBorderBottom(BorderStyle.THIN);
                lockedStyle.setBorderRight(BorderStyle.THIN);

                // Editable column style
                XSSFCellStyle editStyle = workbook.createCellStyle();
                editStyle.setBorderBottom(BorderStyle.THIN);
                editStyle.setBorderRight(BorderStyle.THIN);
                editStyle.setAlignment(HorizontalAlignment.CENTER);

                // Header row
                Row headerRow = dataSheet.createRow(0);
                headerRow.setHeightInPoints(24);
                String[] headers = {"Ma CT", "Ten chuong trinh dao tao", "Tieu chuan doi sanh (QS Asia University Rankings)"};
                for (int col = 0; col < headers.length; col++) {
                    Cell cell = headerRow.createCell(col);
                    cell.setCellValue(headers[col]);
                    cell.setCellStyle(headerStyle);
                }

                // Data rows
                for (int i = 0; i < programs.size(); i++) {
                    Map<String, Object> prog = programs.get(i);
                    Row row = dataSheet.createRow(i + 1);
                    row.setHeightInPoints(18);

                    Cell codeCell = row.createCell(0);
                    codeCell.setCellValue(prog.get("code") != null ? prog.get("code").toString() : "");
                    codeCell.setCellStyle(lockedStyle);

                    Cell nameCell = row.createCell(1);
                    nameCell.setCellValue(prog.get("name") != null ? prog.get("name").toString() : "");
                    nameCell.setCellStyle(lockedStyle);

                    Cell stdCell = row.createCell(2);
                    stdCell.setCellValue("");
                    stdCell.setCellStyle(editStyle);
                }

                // Dropdown validation
                if (!programs.isEmpty()) {
                    XSSFDataValidationHelper dvHelper = new XSSFDataValidationHelper(dataSheet);
                    XSSFDataValidationConstraint dvConstraint = (XSSFDataValidationConstraint)
                        dvHelper.createExplicitListConstraint(VALID_BENCHMARK_TYPES);
                    org.apache.poi.ss.util.CellRangeAddressList addressList =
                        new org.apache.poi.ss.util.CellRangeAddressList(1, programs.size(), 2, 2);
                    XSSFDataValidation validation = (XSSFDataValidation)
                        dvHelper.createValidation(dvConstraint, addressList);
                    validation.setShowErrorBox(false);
                    dataSheet.addValidationData(validation);
                }

                dataSheet.createFreezePane(0, 1);

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                workbook.write(baos);
                byte[] bytes = baos.toByteArray();

                String fileName = "mau_k602_doi_sanh_ctdt.xlsx";
                HttpHeaders responseHeaders = new HttpHeaders();
                responseHeaders.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                responseHeaders.set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
                responseHeaders.setContentLength(bytes.length);

                return ResponseEntity.ok().headers(responseHeaders).body(bytes);
            }

        } catch (Exception e) {
            log.error("Error generating K6.02 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/k602/upload
    // -------------------------------------------------------------------------
    @PostMapping("/upload")
    public ResponseEntity<String> uploadBenchmarkingData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period_code", required = false) String periodCodeParam,
            @RequestParam(value = "period", required = false) String periodParam,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {

        String periodCode = (periodParam != null && !periodParam.isBlank())
                ? periodParam
                : (periodCodeParam != null && !periodCodeParam.isBlank() ? periodCodeParam : "SCHOOLYEAR_2025-2026");
        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "File khong hop le hoac trong.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Khong the doc tep tai len: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            Sheet sheet = workbook.getSheet("Danh sach CTDT");
            if (sheet == null) sheet = workbook.getSheetAt(0);

            DataFormatter formatter = new DataFormatter();
            String normalizedPeriod = normalizePeriod(periodCode);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "mau_k602_doi_sanh_ctdt.xlsx";

            List<K602Row> parsedRows = new ArrayList<>();
            int totalRows = 0;
            int benchmarkedCount = 0;
            int qsAsiaCount = 0;
            int otherCount = 0;
            JSONArray previewRows = new JSONArray();

            for (int rowIdx = 1; rowIdx <= sheet.getLastRowNum(); rowIdx++) {
                Row row = sheet.getRow(rowIdx);
                if (row == null) continue;

                String programCode = formatter.formatCellValue(row.getCell(0)).trim();
                String programName = formatter.formatCellValue(row.getCell(1)).trim();
                String rawStd      = formatter.formatCellValue(row.getCell(2)).trim();

                if (programCode.isEmpty() && programName.isEmpty()) continue;

                String benchStd = null;
                if (!rawStd.isEmpty() && !rawStd.equalsIgnoreCase("CHƯA") && !rawStd.equalsIgnoreCase("KHÔNG") && !rawStd.equals("-")) {
                    String[] tokens = rawStd.split("[,;+/]+");
                    LinkedHashSet<String> standards = new LinkedHashSet<>();
                    for (String token : tokens) {
                        String t = token.trim();
                        if (t.isEmpty()) continue;
                        String up = t.toUpperCase();
                        if (up.contains("QS")) standards.add("QS Asia University Rankings");
                        else standards.add(t);
                    }
                    if (!standards.isEmpty()) {
                        benchStd = String.join(", ", standards);
                    }
                }

                Long programId = null;
                if (!programCode.isEmpty()) {
                    List<Map<String, Object>> idRows = jdbcTemplate.queryForList(
                        "SELECT TOP 1 id FROM training_programs WHERE code = ?", programCode
                    );
                    if (!idRows.isEmpty() && idRows.get(0).get("id") != null) {
                        programId = ((Number) idRows.get(0).get("id")).longValue();
                    }
                }

                K602Row rec = new K602Row();
                rec.programId = programId;
                rec.programCode = programCode.isEmpty() ? null : programCode;
                rec.programName = programName.isEmpty() ? programCode : programName;
                rec.benchmarkStandard = benchStd;
                parsedRows.add(rec);

                totalRows++;
                if (benchStd != null) {
                    benchmarkedCount++;
                    String upper = benchStd.toUpperCase();
                    if (upper.contains("QS")) qsAsiaCount++;
                    if (hasOtherStandard(benchStd)) otherCount++;
                }

                if (previewRows.length() < 200) {
                    JSONObject pr = new JSONObject();
                    pr.put("programCode", programCode);
                    pr.put("programName", programName);
                    pr.put("benchmarkStandard", benchStd != null ? benchStd : "");
                    previewRows.put(pr);
                }
            }

            if (totalRows == 0) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng chương trình đào tạo hợp lệ nào trong tệp Excel K6.02.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double ratio = Math.round((benchmarkedCount * 100.0 / totalRows) * 100.0) / 100.0;

            if (batchLedgerService != null) {
                final int fTotal = totalRows;
                final int fBench = benchmarkedCount;
                final String fPeriod = normalizedPeriod;
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "K6.02";
                incoming.periodCode = normalizedPeriod;
                incoming.reportPeriodLabel = normalizedPeriod;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) fBench;
                incoming.denominator = (double) fTotal;
                incoming.sharedDenominator = false;
                incoming.computedValue = ratio;
                incoming.rowCount = fTotal;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;

                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededK602(fPeriod),
                    committed -> {
                        String newBatchId = committed.createdBatch.batchId;
                        for (K602Row rec : parsedRows) {
                            jdbcTemplate.update(
                                "INSERT INTO kpi_k602_benchmarking_data " +
                                "(period_code, program_id, program_name, program_code, benchmark_standard, uploaded_by, batch_id) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                                fPeriod, rec.programId, rec.programName, rec.programCode,
                                rec.benchmarkStandard, uploadedBy, newBatchId
                            );
                        }
                    },
                    () -> buildK602DataResponse(fPeriod));
            }

            UUID batchId = UUID.randomUUID();
            // Delete previous batch for this period
            jdbcTemplate.update(
                "DELETE FROM kpi_k602_benchmarking_data WHERE period_code = ? OR period_code = ?",
                normalizedPeriod, periodCode
            );

            for (K602Row rec : parsedRows) {
                jdbcTemplate.update(
                    "INSERT INTO kpi_k602_benchmarking_data " +
                    "(period_code, program_id, program_name, program_code, benchmark_standard, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    normalizedPeriod, rec.programId, rec.programName, rec.programCode,
                    rec.benchmarkStandard, uploadedBy, batchId.toString()
                );
            }

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("batch_id", batchId.toString());
            result.put("total", totalRows);
            result.put("benchmarked", benchmarkedCount);
            result.put("not_benchmarked", totalRows - benchmarkedCount);
            result.put("qs_asia_count", qsAsiaCount);
            result.put("other_count", otherCount);
            result.put("ratio", ratio);
            result.put("rows", previewRows);
            result.put("message", "Da xu ly " + totalRows + " chuong trinh, doi sanh: " + benchmarkedCount + " CTDT (" + ratio + "%).");

            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error processing K6.02 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Loi xu ly file Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private static class K602Row {
        Long programId;
        String programCode;
        String programName;
        String benchmarkStandard;
    }

    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        String normalizedPeriod = normalizePeriod(period);
        if (batchLedgerService != null) {
            return batchLedgerService.executeDeleteAllBatches("K6.02", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededK602(normalizedPeriod),
                () -> {}, () -> buildK602DataResponse(normalizedPeriod));
        }
        int deleted = jdbcTemplate.update("DELETE FROM kpi_k602_benchmarking_data WHERE period_code = ? OR period_code = ?", normalizedPeriod, period);
        return ResponseEntity.ok(new JSONObject().put("status", "SUCCESS").put("deleted", deleted).toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchK602(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period);
        return batchLedgerService.executeDeleteSingleBatch("K6.02", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, () -> ensureLegacySeededK602(p),
            outcome -> {}, () -> buildK602DataResponse(p));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchK602(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        return batchLedgerService.executeRenameBatch("K6.02", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildK602DataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchK602(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        return batchLedgerService.executeRestoreBatch("K6.02", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, body, outcome -> {}, () -> buildK602DataResponse(p));
    }

    private void ensureLegacySeededK602(String normalizedPeriod) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT benchmark_standard, batch_id, uploaded_by FROM kpi_k602_benchmarking_data WHERE period_code = ?",
                normalizedPeriod);
            if (rows.isEmpty()) return;
            int total = rows.size();
            int bench = 0;
            String batchId = null;
            Integer uploadedBy = null;
            for (Map<String, Object> r : rows) {
                String b = r.get("benchmark_standard") != null ? r.get("benchmark_standard").toString().trim() : "";
                if (!b.isEmpty()) bench++;
                if (batchId == null && r.get("batch_id") != null) batchId = r.get("batch_id").toString();
                if (uploadedBy == null && r.get("uploaded_by") instanceof Number) uploadedBy = ((Number) r.get("uploaded_by")).intValue();
            }
            double ratio = total > 0 ? Math.round((bench * 100.0 / total) * 100.0) / 100.0 : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("K6.02", normalizedPeriod, normalizedPeriod,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId != null ? batchId : ("LEGACY_K602_" + normalizedPeriod),
                KpiShortFormController.ShortShape.RATIO, (double) bench, (double) total, ratio, total,
                "EXCEL_UPLOAD", null, null, uploadedBy);
        } catch (Exception e) { log.debug("ensureLegacySeededK602 notice: {}", e.getMessage()); }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/k602/data?period=SCHOOLYEAR_2025-2026
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getBenchmarkingData(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period) {

        try {
            String normalizedPeriod = normalizePeriod(period);
            JSONObject result = buildK602DataResponse(normalizedPeriod);
            result.put("status", "SUCCESS");
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error fetching K6.02 data for period {}", period, e);
            JSONObject result = new JSONObject();
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private JSONObject buildK602DataResponse(String normalizedPeriod) {
        JSONObject result = new JSONObject();
        List<Map<String, Object>> rows;
        if (batchLedgerService != null) {
            ensureLegacySeededK602(normalizedPeriod);
            List<KpiBatchLedgerService.BatchRecord> active = batchLedgerService.listBatches(
                "K6.02", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
            if (!active.isEmpty()) {
                String activeBatchId = active.get(active.size() - 1).batchId;
                rows = jdbcTemplate.queryForList(
                    "SELECT id, program_id, program_name, program_code, benchmark_standard, uploaded_at " +
                    "FROM kpi_k602_benchmarking_data WHERE period_code = ? AND batch_id = ? " +
                    "ORDER BY program_code, program_name",
                    normalizedPeriod, activeBatchId
                );
            } else {
                rows = Collections.emptyList();
            }
        } else {
            rows = jdbcTemplate.queryForList(
                "SELECT id, program_id, program_name, program_code, benchmark_standard, uploaded_at " +
                "FROM kpi_k602_benchmarking_data WHERE period_code = ? " +
                "ORDER BY program_code, program_name",
                normalizedPeriod
            );
        }

        int total = rows.size();
        int benchmarked = 0;
        int qsAsia = 0;
        int other = 0;

        JSONArray arr = new JSONArray();
        for (Map<String, Object> row : rows) {
            JSONObject obj = new JSONObject();
            obj.put("id", row.get("id"));
            obj.put("programId", row.get("program_id"));
            obj.put("programName", row.get("program_name") != null ? row.get("program_name").toString() : "");
            obj.put("programCode", row.get("program_code") != null ? row.get("program_code").toString() : "");
            String benchStd = row.get("benchmark_standard") != null ? row.get("benchmark_standard").toString().trim() : "";
            obj.put("benchmarkStandard", benchStd);
            if (!benchStd.isEmpty()) {
                benchmarked++;
                String upper = benchStd.toUpperCase();
                if (upper.contains("QS")) qsAsia++;
                if (hasOtherStandard(benchStd)) other++;
            }
            obj.put("uploadedAt", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            arr.put(obj);
        }

        double ratio = total > 0 ? Math.round((benchmarked * 100.0 / total) * 100.0) / 100.0 : 0.0;

        result.put("period_code", normalizedPeriod);
        result.put("total", total);
        result.put("benchmarked", benchmarked);
        result.put("not_benchmarked", total - benchmarked);
        result.put("qs_asia_count", qsAsia);
        result.put("other_count", other);
        result.put("ratio", ratio);
        result.put("active_rate", total > 0 ? ratio : JSONObject.NULL);
        result.put("count", total);
        result.put("rows", arr);
        result.put("data", arr);

        if (batchLedgerService != null) {
            batchLedgerService.appendBatchFieldsToDataResponse(result, "K6.02", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/k602/ratio?period=SCHOOLYEAR_2025-2026
    // -------------------------------------------------------------------------
    @GetMapping("/ratio")
    public ResponseEntity<String> getBenchmarkingRatio(
            @RequestParam(value = "period", defaultValue = "SCHOOLYEAR_2025-2026") String period) {

        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period);

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT benchmark_standard FROM kpi_k602_benchmarking_data WHERE period_code = ? OR period_code = ?",
                normalizedPeriod, period
            );

            if (rows.isEmpty()) {
                result.put("status", "EMPTY");
                result.put("message", "Chua co du lieu cho ky " + period);
                result.put("ratio", 0.0);
                return ResponseEntity.ok(result.toString());
            }

            int total = rows.size();
            int benchmarked = 0;
            int qsAsia = 0;
            int otherCount = 0;

            for (Map<String, Object> r : rows) {
                String benchStd = r.get("benchmark_standard") != null ? r.get("benchmark_standard").toString().trim() : "";
                if (!benchStd.isEmpty()) {
                    benchmarked++;
                    String upper = benchStd.toUpperCase();
                    if (upper.contains("QS")) qsAsia++;
                    if (hasOtherStandard(benchStd)) otherCount++;
                }
            }

            double ratio = total > 0 ? Math.round((benchmarked * 100.0 / total) * 100.0) / 100.0 : 0.0;

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("total", total);
            result.put("benchmarked", benchmarked);
            result.put("not_benchmarked", total - benchmarked);
            result.put("qs_asia_count", qsAsia);
            result.put("other_count", otherCount);
            result.put("ratio", ratio);
            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error calculating K6.02 ratio for period {}", period, e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }
}
