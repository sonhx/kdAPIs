package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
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
class KpiH408ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private KpiH408Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(controller, "batchLedgerService", null);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(jdbcTemplate.queryForList(anyString())).thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(anyString(), anyString())).thenReturn(Collections.emptyList());
    }

    @Test
    void shortAndLongTemplatesBothReturnUnifiedThreeColumnWorkbook() throws Exception {
        MvcResult shortRes = mockMvc.perform(get("/kpi/h408/template"))
                .andExpect(status().isOk())
                .andReturn();
        assertUnifiedThreeColumnTemplate(shortRes.getResponse().getContentAsByteArray(), "SHORT");

        MvcResult longRes = mockMvc.perform(get("/kpi/h408/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();
        assertUnifiedThreeColumnTemplate(longRes.getResponse().getContentAsByteArray(), "LONG");
    }

    @Test
    void legacyLongFormFlagReturnsEighteenColumnAlumniSurveyTemplate() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/h408/template").param("legacy_long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        assertNotNull(meta);
        assertEquals("LONG", meta.profile);
        assertTrue(meta.kpiCodes.contains("H4.08"));

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Khao sat cuu SV (H4.08)", wb.getSheetName(0));
            assertEquals(18, wb.getSheetAt(0).getRow(0).getLastCellNum());
        }
    }

    @Test
    void uploadAcceptsUnifiedThreeColumnWorkbookForBothShortAndLongProfiles() throws Exception {
        byte[] longTpl = mockMvc.perform(get("/kpi/h408/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();
        byte[] shortTpl = mockMvc.perform(get("/kpi/h408/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledLong = fillSummaryWorkbook(longTpl, "2026", 90, 100);
        MvcResult longRes = mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_long.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledLong))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject longJson = new JSONObject(longRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", longJson.getString("status"));
        assertEquals(90.0, longJson.getDouble("active_value"), 0.001);

        byte[] filledShort = fillSummaryWorkbook(shortTpl, "2026", 85, 100);
        MvcResult shortRes = mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_short.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledShort))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject shortJson = new JSONObject(shortRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", shortJson.getString("status"));
        assertEquals(85.0, shortJson.getDouble("active_value"), 0.001);

        verify(jdbcTemplate, times(2)).update(
                contains("INSERT INTO dbo.kpi_h408_employment_summary"),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
        );
    }

    @Test
    void uploadRejectsInvalidYearNonIntegerBadRatioPeriodMismatchAndWrongKpiTemplate() throws Exception {
        byte[] tpl = mockMvc.perform(get("/kpi/h408/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // Invalid year format
        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "bad_year.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                fillSummaryWorkbook(tpl, "2025-2026", 90, 100)))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Non-integer count
        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "float.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                fillSummaryWorkbook(tpl, "2026", 90.5, 100)))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Equal / greater employed than total
        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "equal.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                fillSummaryWorkbook(tpl, "2026", 100, 100)))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Policy 1A period mismatch
        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mismatch.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                fillSummaryWorkbook(tpl, "2025", 90, 100)))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Wrong KPI template metadata (K6.03)
        byte[] wrongKpi;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            wb.createSheet("TongHop").createRow(0).createCell(0).setCellValue("Wrong");
            wb.write(bos);
            wrongKpi = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                    bos.toByteArray(), "LONG", "K6.03", "mau_k603.xlsx"
            );
        }
        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_k603.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", wrongKpi))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void uploadStillParsesLegacyEighteenColumnAlumniSurveyWorkbook() throws Exception {
        byte[] legacyBytes = mockMvc.perform(get("/kpi/h408/template").param("legacy_long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        MvcResult res = mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_legacy.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", legacyBytes))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(res.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        verify(jdbcTemplate, times(1)).batchUpdate(
                contains("INSERT INTO dbo.alumni_responses"),
                any(BatchPreparedStatementSetter.class)
        );
    }

    @Test
    void multiBatchShortSummaryRecomputeUsesAggregateSnapshotWhenAlumniResponsesEmpty() throws Exception {
        KpiBatchLedgerService ledgerMock = mock(KpiBatchLedgerService.class);
        ReflectionTestUtils.setField(controller, "batchLedgerService", ledgerMock);

        KpiBatchLedgerService.BatchRecord batch = new KpiBatchLedgerService.BatchRecord();
        batch.batchId = "BATCH_H408_1";
        batch.batchNo = 1;
        batch.fileName = "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx";

        KpiBatchLedgerService.AggregateSnapshot agg = new KpiBatchLedgerService.AggregateSnapshot(
                1, "RATIO", 180.0, 200.0, null, null, false, 90.0, null
        );

        KpiBatchLedgerService.PreviewReport preview = new KpiBatchLedgerService.PreviewReport();
        preview.effectiveMode = KpiBatchLedgerService.UploadMode.APPEND;
        preview.requiresModeSelection = false;

        KpiBatchLedgerService.CommitOutcome committed = new KpiBatchLedgerService.CommitOutcome(
                "OP_1",
                KpiBatchLedgerService.UploadMode.APPEND,
                batch,
                List.of(batch),
                agg,
                Collections.emptyList()
        );

        when(ledgerMock.isPeriodApproved("H4.08", "ANNUAL_2026")).thenReturn(false);
        when(ledgerMock.listBatches("H4.08", "ANNUAL_2026", KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false))
                .thenReturn(Collections.emptyList(), List.of(batch));
        when(ledgerMock.evaluatePreview(any(), any(), any(), anyList())).thenReturn(preview);
        when(ledgerMock.commitBatch(any(), any(), any(), anyList())).thenReturn(committed);
        when(jdbcTemplate.queryForList(contains("FROM dbo.alumni_responses"), any(Object[].class)))
                .thenReturn(Collections.emptyList());

        byte[] tpl = mockMvc.perform(get("/kpi/h408/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        mockMvc.perform(multipart("/kpi/h408/upload")
                        .file(new MockMultipartFile("file", "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                fillSummaryWorkbook(tpl, "2026", 90, 100)))
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> totalRawCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> totalRespCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> employedCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> rateCaptor = ArgumentCaptor.forClass(Object.class);

        verify(jdbcTemplate).update(
                sqlCaptor.capture(),
                eq("ANNUAL_2026"),
                eq("2026"),
                totalRawCaptor.capture(),
                totalRespCaptor.capture(),
                employedCaptor.capture(),
                rateCaptor.capture(),
                any(),
                any(),
                any(),
                eq("BATCH_H408_1")
        );
        assertTrue(sqlCaptor.getValue().contains("INSERT INTO dbo.kpi_h408_employment_summary"));
        assertEquals(200, totalRawCaptor.getValue());
        assertEquals(200, totalRespCaptor.getValue());
        assertEquals(180, employedCaptor.getValue());
        assertEquals(90.0, ((Number) rateCaptor.getValue()).doubleValue(), 0.001);
    }

    private void assertUnifiedThreeColumnTemplate(byte[] bytes, String expectedProfile) throws Exception {
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        assertNotNull(meta);
        assertEquals(expectedProfile, meta.profile);
        assertTrue(meta.kpiCodes.contains("H4.08"));

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("TongHop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Row header = wb.getSheetAt(0).getRow(3);
            assertNotNull(header);
            assertEquals(3, header.getLastCellNum());
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Số SV có việc làm trong 12 tháng", header.getCell(1).getStringCellValue());
            assertEquals("Tổng SV khảo sát", header.getCell(2).getStringCellValue());
        }
    }

    private byte[] fillSummaryWorkbook(byte[] templateBytes, String year, double employed, double total) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("TongHop");
            assertNotNull(sheet, "TongHop sheet must exist");
            Row row5 = sheet.getRow(4);
            if (row5 == null) row5 = sheet.createRow(4);
            Cell yearCell = row5.getCell(0) != null ? row5.getCell(0) : row5.createCell(0);
            KpiTemplateProfileHelper.setCellStringSafely(yearCell, year);
            Cell empCell = row5.getCell(1) != null ? row5.getCell(1) : row5.createCell(1);
            KpiTemplateProfileHelper.setCellNumericSafely(empCell, employed);
            Cell totCell = row5.getCell(2) != null ? row5.getCell(2) : row5.createCell(2);
            KpiTemplateProfileHelper.setCellNumericSafely(totCell, total);
            wb.write(bos);
            return bos.toByteArray();
        }
    }
}
