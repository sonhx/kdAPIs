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
}
