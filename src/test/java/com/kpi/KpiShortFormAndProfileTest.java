package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiShortFormAndProfileTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private KpiSourcePrecedenceService sourcePrecedenceService;

    @InjectMocks
    private KpiShortFormController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(jdbcTemplate.queryForList(contains("kpi_short_form_entries"), any(Object[].class)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("kpi_short_form_entries"), anyString()))
                .thenReturn(Collections.emptyList());
        when(sourcePrecedenceService.getPeriodSourceStatus(anyString(), anyString()))
                .thenReturn(null);
        when(sourcePrecedenceService.checkConflict(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(KpiSourcePrecedenceService.ConflictCheckResult.ok());
        when(sourcePrecedenceService.applyShortFormValue(anyString(), anyString(), anyDouble(), anyString(), anyString(), any()))
                .thenReturn(new KpiSourcePrecedenceService.SyncOutcome(true, false, false, null, null, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT));
    }

    @Test
    void templateProfileHelperLoadsCanonicalShortAndLongAndValidatesMetadata() throws Exception {
        byte[] k603Short = KpiTemplateProfileHelper.loadCanonicalTemplate(
                "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                KpiTemplateProfileHelper.PROFILE_SHORT,
                null
        );
        byte[] k603Long = KpiTemplateProfileHelper.loadCanonicalTemplate(
                "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                KpiTemplateProfileHelper.PROFILE_LONG,
                null
        );
        assertNotNull(k603Short, "Canonical SHORT K6.03 template should exist");
        assertNotNull(k603Long, "Canonical LONG K6.03 template should exist");

        KpiTemplateProfileHelper.TemplateMetadata shortMeta = KpiTemplateProfileHelper.readMetadata(k603Short);
        KpiTemplateProfileHelper.TemplateMetadata longMeta = KpiTemplateProfileHelper.readMetadata(k603Long);
        assertNotNull(shortMeta);
        assertNotNull(longMeta);
        assertEquals("SHORT", shortMeta.profile);
        assertEquals("LONG", longMeta.profile);
        assertTrue(shortMeta.kpiCodes.contains("K6.03"));
        assertTrue(longMeta.kpiCodes.contains("K6.03"));

        // Matching profile passes
        assertNull(KpiTemplateProfileHelper.validateUploadedTemplate(k603Short, "K6.03", "SHORT", true));
        assertNull(KpiTemplateProfileHelper.validateUploadedTemplate(k603Long, "K6.03", "LONG", true));

        // Mismatched profile fails
        String mismatchErr = KpiTemplateProfileHelper.validateUploadedTemplate(k603Long, "K6.03", "SHORT", true);
        assertNotNull(mismatchErr);
        assertTrue(mismatchErr.contains("không khớp"));

        // Wrong KPI code fails
        String wrongKpiErr = KpiTemplateProfileHelper.validateUploadedTemplate(k603Short, "K6.04", "SHORT", true);
        assertNotNull(wrongKpiErr);
        assertTrue(wrongKpiErr.contains("K6.03"));
        assertTrue(wrongKpiErr.contains("K6.04"));

        // Dynamic workbook without metadata gets stamped cleanly
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            wb.createSheet("Data").createRow(0).createCell(0).setCellValue("Test");
            wb.write(bos);
            byte[] unstamped = bos.toByteArray();
            assertNull(KpiTemplateProfileHelper.validateUploadedTemplate(unstamped, "K6.03", "SHORT", true));

            byte[] stamped = KpiTemplateProfileHelper.stampKeywordsIfMissing(unstamped, "SHORT", "K6.03", "test.xlsx");
            KpiTemplateProfileHelper.TemplateMetadata stampedMeta = KpiTemplateProfileHelper.readMetadata(stamped);
            assertNotNull(stampedMeta);
            assertEquals("SHORT", stampedMeta.profile);
            assertTrue(stampedMeta.kpiCodes.contains("K6.03"));
        }
    }

    @Test
    void registryAndTemplateDownloadWorkForUnifiedShortApi() throws Exception {
        MvcResult regRes = mockMvc.perform(get("/kpi/short/registry"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject regJson = new JSONObject(regRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", regJson.getString("status"));
        assertTrue(regJson.getInt("count") >= 40);

        MvcResult tplRes = mockMvc.perform(get("/kpi/short/K6.03/template"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] bytes = tplRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        assertNotNull(meta);
        assertEquals("SHORT", meta.profile);
        assertTrue(meta.kpiCodes.contains("K6.03"));
    }

    @Test
    void uploadShortRejectsLongTemplateAndAcceptsValidShortTemplate() throws Exception {
        byte[] k603Long = KpiTemplateProfileHelper.loadCanonicalTemplate(
                "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                KpiTemplateProfileHelper.PROFILE_LONG,
                null
        );
        MockMultipartFile longFile = new MockMultipartFile(
                "file", "mau_k603.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                k603Long
        );
        mockMvc.perform(multipart("/kpi/short/K6.03/upload")
                        .file(longFile)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Fill canonical SHORT K6.03 template and upload
        byte[] k603Short = KpiTemplateProfileHelper.loadCanonicalTemplate(
                "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                KpiTemplateProfileHelper.PROFILE_SHORT,
                null
        );
        byte[] filledShort;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(k603Short));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row5 = sheet.getRow(4);
            if (row5 == null) row5 = sheet.createRow(4);
            row5.createCell(0).setCellValue("2026");
            row5.createCell(1).setCellValue(20);
            row5.createCell(2).setCellValue(17);
            wb.write(bos);
            filledShort = bos.toByteArray();
        }
        filledShort = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                filledShort, "SHORT", "K6.03", "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx");

        MockMultipartFile shortFile = new MockMultipartFile(
                "file", "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledShort
        );

        MvcResult okRes = mockMvc.perform(multipart("/kpi/short/K6.03/upload")
                        .file(shortFile)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(okRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(85.0, json.getDouble("active_value"), 0.001);
        verify(sourcePrecedenceService, times(1)).applyShortFormValue(
                eq("K6.03"), eq("ANNUAL_2026"), eq(85.0), anyString(), eq("ADMIN_SHORT_EXCEL"), any());
    }

    @Test
    void saveShortReturns409WhenDeptLongExistsAndSucceedsWithConfirmOverrideAndRevertsOnDelete() throws Exception {
        when(sourcePrecedenceService.checkConflict("K6.03", "ANNUAL_2026", "ADMIN_SHORT", false))
                .thenReturn(KpiSourcePrecedenceService.ConflictCheckResult.conflict(
                        "DEPT_LONG", 82.5, "Đơn vị đã nộp dữ liệu chi tiết (82.5)."));
        when(sourcePrecedenceService.checkConflict("K6.03", "ANNUAL_2026", "ADMIN_SHORT", true))
                .thenReturn(KpiSourcePrecedenceService.ConflictCheckResult.ok());
        when(sourcePrecedenceService.applyShortFormValue(eq("K6.03"), eq("ANNUAL_2026"), eq(90.0), anyString(), anyString(), any()))
                .thenReturn(new KpiSourcePrecedenceService.SyncOutcome(true, true, false, 82.5, null, "ADMIN_SHORT"));

        // 1. Without confirm_override -> HTTP 409 Conflict
        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":18,\"denominator\":20}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("CONFLICT"))
                .andExpect(jsonPath("$.existing_profile").value("DEPT_LONG"))
                .andExpect(jsonPath("$.existing_value").value(82.5));

        // 2. With confirm_override=true -> HTTP 200 OK & overrode_dept_long=true
        mockMvc.perform(post("/kpi/short/K6.03/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":18,\"denominator\":20,\"confirm_override\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0))
                .andExpect(jsonPath("$.overrode_dept_long").value(true));

        // 3. Delete short override -> restores backed-up DEPT_LONG value (82.5)
        when(sourcePrecedenceService.revertShortFormOverride("K6.03", "ANNUAL_2026", 1))
                .thenReturn(new KpiSourcePrecedenceService.SyncOutcome(true, false, true, 90.0, 82.5, "DEPT_LONG"));

        mockMvc.perform(delete("/kpi/short/K6.03/data")
                        .param("period", "ANNUAL_2026")
                        .param("actor_id", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.restored_dept_long").value(true))
                .andExpect(jsonPath("$.restored_value").value(82.5))
                .andExpect(jsonPath("$.active_input_profile").value("DEPT_LONG"));
    }

    @Test
    void h408ShortFormEnforcesYearFormatIntegerAndStrictInequalityAndIsolatesProfiles() throws Exception {
        // 1. Short template download returns SHORT metadata stamped with H4.08
        MvcResult tplRes = mockMvc.perform(get("/kpi/short/H4.08/template"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] canonicalShort = tplRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata shortMeta = KpiTemplateProfileHelper.readMetadata(canonicalShort);
        assertNotNull(shortMeta);
        assertEquals("SHORT", shortMeta.profile);
        assertTrue(shortMeta.kpiCodes.contains("H4.08"));

        // 2. Valid short upload (2026, 90, 100) -> 200 OK, active_value = 90.0
        byte[] validShort = fillH408ShortWorkbook(canonicalShort, "2026", 90.0, 100.0);
        MockMultipartFile validFile = new MockMultipartFile(
                "file", "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                validShort
        );
        MvcResult okRes = mockMvc.perform(multipart("/kpi/short/H4.08/upload")
                        .file(validFile)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject okJson = new JSONObject(okRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", okJson.getString("status"));
        assertEquals(90.0, okJson.getDouble("active_value"), 0.001);

        // 3. Invalid year formats -> 400 Bad Request
        for (String badYear : List.of("2025-2026", "26", "1999", "2101")) {
            byte[] badYearBytes = fillH408ShortWorkbook(canonicalShort, badYear, 90.0, 100.0);
            MockMultipartFile badYearFile = new MockMultipartFile(
                    "file", "mau_h408_bad_year.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    badYearBytes
            );
            mockMvc.perform(multipart("/kpi/short/H4.08/upload")
                            .file(badYearFile)
                            .param("period", "ANNUAL_2026"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("ERROR"));
        }

        // 4. Non-integer counts -> 400 Bad Request
        byte[] nonIntBytes = fillH408ShortWorkbook(canonicalShort, "2026", 90.5, 100.0);
        mockMvc.perform(multipart("/kpi/short/H4.08/upload")
                        .file(new MockMultipartFile("file", "mau_h408_float.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", nonIntBytes))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 5. Equal or smaller denominator -> 400 Bad Request
        for (double[] badPair : new double[][]{{100.0, 100.0}, {105.0, 100.0}}) {
            byte[] badRatioBytes = fillH408ShortWorkbook(canonicalShort, "2026", badPair[0], badPair[1]);
            mockMvc.perform(multipart("/kpi/short/H4.08/upload")
                            .file(new MockMultipartFile("file", "mau_h408_bad_ratio.xlsx",
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", badRatioBytes))
                            .param("period", "ANNUAL_2026"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("ERROR"));
        }

        // 6. Manual save validations -> accept 90/100, reject 90.5/100 and 100/100
        mockMvc.perform(post("/kpi/short/H4.08/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":90,\"denominator\":100}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0));

        mockMvc.perform(post("/kpi/short/H4.08/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":90.5,\"denominator\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        mockMvc.perform(post("/kpi/short/H4.08/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"numerator\":100,\"denominator\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 7. KpiH408Controller long_form=true returns unified 3-column template stamped LONG; legacy_long_form=true returns 18-column survey
        KpiH408Controller h408LongController = new KpiH408Controller();
        org.springframework.test.util.ReflectionTestUtils.setField(h408LongController, "jdbcTemplate", jdbcTemplate);
        MockMvc h408LongMockMvc = MockMvcBuilders.standaloneSetup(h408LongController).build();

        MvcResult longTplRes = h408LongMockMvc.perform(get("/kpi/h408/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] longTemplateBytes = longTplRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata longMeta = KpiTemplateProfileHelper.readMetadata(longTemplateBytes);
        assertNotNull(longMeta);
        assertEquals("LONG", longMeta.profile);
        assertTrue(longMeta.kpiCodes.contains("H4.08"));
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(longTemplateBytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("TongHop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertEquals(3, wb.getSheetAt(0).getRow(3).getLastCellNum());
        }

        MvcResult legacyTplRes = h408LongMockMvc.perform(get("/kpi/h408/template").param("legacy_long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] legacyTemplateBytes = legacyTplRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata legacyMeta = KpiTemplateProfileHelper.readMetadata(legacyTemplateBytes);
        assertNotNull(legacyMeta);
        assertEquals("LONG", legacyMeta.profile);
        assertTrue(legacyMeta.kpiCodes.contains("H4.08"));

        mockMvc.perform(multipart("/kpi/short/H4.08/upload")
                        .file(new MockMultipartFile("file", "mau_h408_legacy_long.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", legacyTemplateBytes))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 8. Unified 3-column H4.08 workbook (both LONG and SHORT) is accepted by KpiH408Controller upload
        byte[] validLong = fillH408ShortWorkbook(longTemplateBytes, "2026", 90.0, 100.0);
        h408LongMockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_long.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", validLong))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0));

        h408LongMockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_short.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", validShort))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0));
    }

    private byte[] fillH408ShortWorkbook(byte[] templateBytes, String year, double employed, double total) throws Exception {
        byte[] filled;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("TongHop");
            assertNotNull(sheet, "TongHop sheet must exist");
            Row row5 = sheet.getRow(4);
            if (row5 == null) row5 = sheet.createRow(4);
            Cell yearCell = row5.getCell(0);
            if (yearCell == null) yearCell = row5.createCell(0);
            yearCell.setCellValue(year);
            Cell empCell = row5.getCell(1);
            if (empCell == null) empCell = row5.createCell(1);
            empCell.setCellValue(employed);
            Cell totCell = row5.getCell(2);
            if (totCell == null) totCell = row5.createCell(2);
            totCell.setCellValue(total);
            wb.write(bos);
            filled = bos.toByteArray();
        }
        return KpiTemplateProfileHelper.stampKeywordsIfMissing(
                filled, "SHORT", "H4.08", "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx"
        );
    }

    @Test
    void t101V2ShortFormTemplateSaveAndUploadWorkWithStrictRatioValidation() throws Exception {
        // 1. Template returns SHORT stamped mau_t101_nhap_hoc_trung_tuyen.xlsx
        MvcResult tplRes = mockMvc.perform(get("/kpi/short/T1.01/template"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] tplBytes = tplRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(tplBytes);
        assertNotNull(meta);
        assertEquals("SHORT", meta.profile);
        assertTrue(meta.kpiCodes.contains("T1.01"));

        // 2. Direct save valid: 4500 / 5000 = 90.0%
        mockMvc.perform(post("/kpi/short/T1.01/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"numerator\":4500,\"denominator\":5000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0));

        // 3. Direct save invalid: 5100 > 5000 rejected with 400
        mockMvc.perform(post("/kpi/short/T1.01/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"numerator\":5100,\"denominator\":5000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 4. Direct save invalid: decimal rejected for T1.01
        mockMvc.perform(post("/kpi/short/T1.01/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"numerator\":4500.5,\"denominator\":5000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 5. Excel upload valid: Năm học=2025-2026, Trúng tuyển=5000, Nhập học=4500
        byte[] validFilled;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(tplBytes));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row row5 = ws.getRow(4);
            if (row5 == null) row5 = ws.createRow(4);
            row5.createCell(0).setCellValue("2025-2026");
            row5.createCell(1).setCellValue(5000);
            row5.createCell(2).setCellValue(4500);
            wb.write(bos);
            validFilled = bos.toByteArray();
        }
        validFilled = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                validFilled, "SHORT", "T1.01", "mau_t101_nhap_hoc_trung_tuyen.xlsx"
        );
        mockMvc.perform(multipart("/kpi/short/T1.01/upload")
                        .file(new MockMultipartFile("file", "mau_t101_nhap_hoc_trung_tuyen.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", validFilled))
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(90.0));
    }

    @Test
    void t102ShortFormTemplateUploadMatchesTemplateHeadersAndComputesRate() throws Exception {
        MvcResult tplRes = mockMvc.perform(get("/kpi/short/T1.02/template"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] tplBytes = tplRes.getResponse().getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(tplBytes));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row5 = sheet.getRow(4);
            if (row5 == null) row5 = sheet.createRow(4);
            Cell yrCell = row5.getCell(0);
            if (yrCell == null) yrCell = row5.createCell(0);
            KpiTemplateProfileHelper.setCellStringSafely(yrCell, "2024-2025");
            Cell retainedCell = row5.getCell(1);
            if (retainedCell == null) retainedCell = row5.createCell(1);
            KpiTemplateProfileHelper.setCellNumericSafely(retainedCell, 4);
            Cell initialCell = row5.getCell(2);
            if (initialCell == null) initialCell = row5.createCell(2);
            KpiTemplateProfileHelper.setCellNumericSafely(initialCell, 7);
            wb.write(bos);
            filledBytes = bos.toByteArray();
        }
        filledBytes = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                filledBytes, "SHORT", "T1.02", "mau_t102_duy_tri_sv.xlsx"
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/short/T1.02/upload")
                        .file(new MockMultipartFile("file", "mau_t102_duy_tri_sv.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledBytes))
                        .param("period", "SCHOOLYEAR_2024-2025"))
                .andReturn();

        String body = uploadRes.getResponse().getContentAsString();
        assertEquals(200, uploadRes.getResponse().getStatus(), "T1.02 upload failed: " + body);
        JSONObject json = new JSONObject(body);
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(57.14, json.getDouble("active_value"), 0.01);
    }

    @Test
    void allRegisteredShortTemplatesParseAndUploadCleanly() throws Exception {
        MvcResult regRes = mockMvc.perform(get("/kpi/short/registry"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject regJson = new JSONObject(regRes.getResponse().getContentAsString());
        org.json.JSONArray items = regJson.getJSONArray("kpis");
        assertTrue(items.length() >= 50, "Expected >= 50 registered short-form KPIs, got " + items.length());

        List<String> failures = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            String code = items.getJSONObject(i).getString("kpi_code");
            KpiShortFormController.ShortKpiSpec spec = KpiShortFormController.resolveSpec(code);
            assertNotNull(spec, "Missing spec for " + code);

            MvcResult tplRes = mockMvc.perform(get("/kpi/short/" + code + "/template"))
                    .andReturn();
            if (tplRes.getResponse().getStatus() != 200) {
                failures.add(code + ": template HTTP " + tplRes.getResponse().getStatus());
                continue;
            }

            byte[] tplBytes = tplRes.getResponse().getContentAsByteArray();
            String periodParam = switch (spec.cycleType) {
                case "annual" -> "ANNUAL_2026";
                case "term" -> "TERM_2025-2026_HK1";
                case "quarterly" -> "QUARTERLY_2026_Q1";
                default -> "SCHOOLYEAR_2025-2026";
            };
            double expectedValue = switch (spec.shape) {
                case SCORE -> 4.25;
                case COUNT -> 5.0;
                case AVG_RATIO -> 2.0;
                case RATIO -> 80.0;
            };

            byte[] filledBytes;
            try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(tplBytes));
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
                Sheet sheet = null;
                for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                    String sn = normalizeHeaderForTest(wb.getSheetName(s));
                    if (!sn.contains("huong") && !sn.contains("guide")) {
                        sheet = wb.getSheetAt(s);
                        break;
                    }
                }
                if (sheet == null) sheet = wb.getSheetAt(0);

                Row headerRow = sheet.getRow(3); // Row 4 (0-indexed 3)
                if (headerRow == null) {
                    failures.add(code + ": missing header row 4");
                    continue;
                }

                // Clear any pre-filled numeric values in rows 5+
                for (int r = 4; r <= sheet.getLastRowNum(); r++) {
                    Row existing = sheet.getRow(r);
                    if (existing == null) continue;
                    for (int c = 0; c < existing.getLastCellNum(); c++) {
                        Cell cell = existing.getCell(c);
                        if (cell != null && (cell.getCellType() == CellType.NUMERIC || cell.getCellType() == CellType.FORMULA)) {
                            KpiTemplateProfileHelper.setCellBlankSafely(cell);
                        }
                    }
                }

                Row row5 = sheet.getRow(4);
                if (row5 == null) row5 = sheet.createRow(4);

                int colTerm = -1, colQuarter = -1, colPeriod = -1, colNum = -1, colDen = -1;
                List<Integer> extraNumericCols = new ArrayList<>();
                for (int c = 0; c < headerRow.getLastCellNum(); c++) {
                    Cell hc = headerRow.getCell(c);
                    String raw = hc == null ? "" : (hc.getCellType() == CellType.STRING ? hc.getStringCellValue() : String.valueOf(hc));
                    String h = normalizeHeaderForTest(raw);
                    if (h.isEmpty() || h.equals("stt")) continue;
                    if (colTerm < 0 && h.contains("hoc ky")) {
                        colTerm = c;
                    } else if (colQuarter < 0 && (h.startsWith("quy") || h.contains("quarter"))) {
                        colQuarter = c;
                    } else if (colPeriod < 0 && (h.contains("nam hoc") || h.contains("ky bao cao")
                            || h.contains("nam / ky") || h.equals("nam") || h.startsWith("nam ("))) {
                        colPeriod = c;
                    } else if (h.contains("ghi chu")) {
                        // ignore notes
                    } else if (colNum < 0 && matchesAnyKeywordForTest(h, spec.numeratorKeywords)) {
                        colNum = c;
                    } else if (colDen < 0 && matchesAnyKeywordForTest(h, spec.denominatorKeywords)) {
                        colDen = c;
                    } else {
                        extraNumericCols.add(c);
                    }
                }

                if (colTerm >= 0) {
                    setCellString(row5, colTerm, "HK1");
                }
                if (colQuarter >= 0) {
                    setCellString(row5, colQuarter, "Q1");
                }
                if (colPeriod >= 0) {
                    String pVal = ("annual".equals(spec.cycleType) || "quarterly".equals(spec.cycleType)) ? "2026" : "2025-2026";
                    setCellString(row5, colPeriod, pVal);
                }

                if (spec.shape == KpiShortFormController.ShortShape.SCORE) {
                    if (colNum >= 0) setCellNumber(row5, colNum, 4.25);
                } else if (spec.shape == KpiShortFormController.ShortShape.COUNT) {
                    // For 3-column sheets like K6.04/C5.04, fill planned/total column with 10 and target column with 5
                    for (int extraCol : extraNumericCols) {
                        setCellNumber(row5, extraCol, 10);
                    }
                    if (colNum >= 0) setCellNumber(row5, colNum, 5);
                } else if (spec.shape == KpiShortFormController.ShortShape.AVG_RATIO) {
                    if (colNum >= 0) setCellNumber(row5, colNum, 40);
                    if (colDen >= 0) setCellNumber(row5, colDen, 20);
                } else {
                    if (colNum >= 0) setCellNumber(row5, colNum, 16);
                    if (colDen >= 0) setCellNumber(row5, colDen, 20);
                }

                wb.write(bos);
                filledBytes = bos.toByteArray();
            }

            filledBytes = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                    filledBytes, "SHORT", code, spec.templateFilename
            );

            MvcResult res = mockMvc.perform(multipart("/kpi/short/" + code + "/upload")
                            .file(new MockMultipartFile("file", spec.templateFilename,
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledBytes))
                            .param("period", periodParam))
                    .andReturn();

            int status = res.getResponse().getStatus();
            String body = res.getResponse().getContentAsString();
            if (status != 200) {
                failures.add(code + " (" + spec.templateFilename + "): HTTP " + status + " -> " + body);
                continue;
            }
            JSONObject json = new JSONObject(body);
            if (!"SUCCESS".equals(json.optString("status"))) {
                failures.add(code + ": status=" + json.optString("status") + " -> " + body);
                continue;
            }
            double actual = json.getDouble("active_value");
            if (Math.abs(actual - expectedValue) > 0.01) {
                failures.add(code + ": expected active_value=" + expectedValue + " but got " + actual);
            }
        }

        assertTrue(failures.isEmpty(), "Short-form template upload failures:\n" + String.join("\n", failures));
    }

    @Test
    void adminShortSubmissionOmitsAdminDepartment() throws Exception {
        Map<String, Object> existingBatch = new LinkedHashMap<>();
        existingBatch.put("id", 1L);
        existingBatch.put("batch_id", "batch-admin-1");
        existingBatch.put("kpi_code", "T1.02");
        existingBatch.put("period_code", "SCHOOLYEAR_2024-2025");
        existingBatch.put("report_period_label", "2024-2025");
        existingBatch.put("input_profile", "ADMIN_SHORT");
        existingBatch.put("batch_no", 1);
        existingBatch.put("batch_label", "Đợt 1");
        existingBatch.put("source_org_id", "ADMIN_ORG");
        existingBatch.put("source_org_name", "Phòng Quản trị");
        existingBatch.put("source_mode", "MANUAL_DIRECT");
        existingBatch.put("upload_mode", "APPEND");
        existingBatch.put("status", "ACTIVE");
        existingBatch.put("short_shape", "RATIO");
        existingBatch.put("numerator", 4.0);
        existingBatch.put("denominator", 7.0);
        existingBatch.put("shared_denominator", 0);
        existingBatch.put("computed_value", 57.14);
        existingBatch.put("row_count", 1);
        existingBatch.put("uploaded_at", "2026-12-28T10:00:00");

        when(jdbcTemplate.queryForList(contains("kpi_upload_batches"), any(Object[].class)))
                .thenReturn(List.of(existingBatch));

        // 1. Dry-run manual save with admin source_org_id/source_org_name must NOT trigger DUPLICATE_SOURCE_ORG
        MvcResult savePreviewRes = mockMvc.perform(post("/kpi/short/T1.02/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2024-2025\",\"numerator\":5,\"denominator\":10,"
                                + "\"upload_mode\":\"APPEND\",\"dry_run\":true,"
                                + "\"source_org_id\":\"ADMIN_ORG\",\"source_org_name\":\"Phòng Quản trị\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PREVIEW"))
                .andReturn();
        String savePreviewBody = savePreviewRes.getResponse().getContentAsString();
        String saveWarnings = new JSONObject(savePreviewBody).getJSONObject("preview").getJSONArray("warnings").toString();
        assertFalse(saveWarnings.contains("DUPLICATE_SOURCE_ORG"),
                "ADMIN_SHORT save must ignore source_org_id: " + saveWarnings);
        assertFalse(saveWarnings.contains("Phòng Quản trị"),
                "ADMIN_SHORT save must not leak source_org_name in warnings: " + saveWarnings);

        // 2. Upload with admin source_org_id/source_org_name must clear both and not use dept name as batch_label
        MvcResult tplRes = mockMvc.perform(get("/kpi/short/T1.02/template"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(tplRes.getResponse().getContentAsByteArray()));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row5 = sheet.getRow(4);
            if (row5 == null) row5 = sheet.createRow(4);
            setCellString(row5, 0, "2024-2025");
            setCellNumber(row5, 1, 5);
            setCellNumber(row5, 2, 10);
            wb.write(bos);
            filledBytes = bos.toByteArray();
        }
        filledBytes = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                filledBytes, "SHORT", "T1.02", "mau_t102_duy_tri_sv.xlsx"
        );

        MvcResult uploadPreviewRes = mockMvc.perform(multipart("/kpi/short/T1.02/upload")
                        .file(new MockMultipartFile("file", "mau_t102_duy_tri_sv.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledBytes))
                        .param("period", "SCHOOLYEAR_2024-2025")
                        .param("upload_mode", "APPEND")
                        .param("dry_run", "true")
                        .param("source_org_id", "ADMIN_ORG")
                        .param("source_org_name", "Phòng Quản trị"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PREVIEW"))
                .andReturn();
        String uploadPreviewBody = uploadPreviewRes.getResponse().getContentAsString();
        String uploadWarnings = new JSONObject(uploadPreviewBody).getJSONObject("preview").getJSONArray("warnings").toString();
        assertFalse(uploadWarnings.contains("DUPLICATE_SOURCE_ORG"),
                "ADMIN_SHORT upload must ignore source_org_id: " + uploadWarnings);
        assertFalse(uploadWarnings.contains("Phòng Quản trị"),
                "ADMIN_SHORT upload must not leak source_org_name in warnings: " + uploadWarnings);

        // 3. Commit upload without explicit batch_label and verify SQL INSERT args omit source_org_id/source_org_name
        when(jdbcTemplate.queryForList(contains("kpi_upload_batches"), any(Object[].class)))
                .thenReturn(Collections.emptyList());
        mockMvc.perform(multipart("/kpi/short/T1.02/upload")
                        .file(new MockMultipartFile("file", "mau_t102_duy_tri_sv.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledBytes))
                        .param("period", "SCHOOLYEAR_2024-2025")
                        .param("upload_mode", "APPEND")
                        .param("source_org_id", "ADMIN_ORG")
                        .param("source_org_name", "Phòng Quản trị"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        org.mockito.invocation.Invocation insertInv = mockingDetails(jdbcTemplate).getInvocations().stream()
                .filter(inv -> "update".equals(inv.getMethod().getName())
                        && inv.getArguments().length >= 2
                        && String.valueOf(inv.getArguments()[0]).contains("INSERT INTO dbo.kpi_upload_batches"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected ADMIN_SHORT INSERT into dbo.kpi_upload_batches"));
        Object[] rawArgs = insertInv.getArguments();
        Object[] insertArgs = (rawArgs.length == 2 && rawArgs[1] instanceof Object[] arr)
                ? arr
                : Arrays.copyOfRange(rawArgs, 1, rawArgs.length);
        assertEquals("ADMIN_SHORT", insertArgs[4], "Expected ADMIN_SHORT profile");
        assertFalse(String.valueOf(insertArgs[6]).contains("Phòng Quản trị"),
                "batch_label must not default to admin department: " + insertArgs[6]);
        assertNull(insertArgs[7], "source_org_id must be null for ADMIN_SHORT");
        assertNull(insertArgs[8], "source_org_name must be null for ADMIN_SHORT");
    }

    private static String normalizeHeaderForTest(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean matchesAnyKeywordForTest(String normalizedHeader, List<String> keywords) {
        for (String kw : keywords) {
            if (normalizedHeader.contains(kw)) return true;
        }
        return false;
    }

    private static void setCellString(Row row, int col, String value) {
        Cell cell = row.getCell(col);
        if (cell == null) cell = row.createCell(col);
        KpiTemplateProfileHelper.setCellStringSafely(cell, value);
    }

    private static void setCellNumber(Row row, int col, double value) {
        Cell cell = row.getCell(col);
        if (cell == null) cell = row.createCell(col);
        KpiTemplateProfileHelper.setCellNumericSafely(cell, value);
    }
}
