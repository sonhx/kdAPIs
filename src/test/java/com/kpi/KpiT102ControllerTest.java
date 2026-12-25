package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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
class KpiT102ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT102Controller t102Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(t102Controller).build();
    }

    @Test
    void t102TemplateContainsExpectedSheets() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t102/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertTrue(wb.getSheetName(0).contains("T1.02"));
            Row headerRow = wb.getSheetAt(0).getRow(3);
            assertNotNull(headerRow);
            assertEquals(4, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("SV tiếp tục"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("Tổng SV"));
            assertNull(headerRow.getCell(4));
        }
    }

    @Test
    void t102UploadParsesExcelAndReturnsRetentionRate() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t102/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4); // Single cycle row (Row 5)
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(14250); // retained
            row.getCell(3).setCellValue(15000); // initial -> 95.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 4);
        dbRow.put("initial_students", 15000);
        dbRow.put("retained_students", 14250);
        dbRow.put("retention_rate", 95.00);
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_t102_duy_tri_sv.xlsx");
        dbRow.put("batch_id", "batch-t102");
        dbRow.put("uploaded_at", "2026-12-16T17:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t102_retention_data WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t102_retention_data ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t102_duy_tri_sv.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t102/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.02"))
                .andExpect(jsonPath("$.active_rate").value(95.0));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void t102SaveManualRejectsRetainedGreaterThanInitial() throws Exception {
        mockMvc.perform(post("/kpi/t102/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"retained_students\":16000,\"initial_students\":15000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void t102UploadRejectsMismatchedSchoolYearAndWritesNothing() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t102/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("2024-2025");
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(14000);
            row.getCell(3).setCellValue(15000);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t102_2024_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t102/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class));
    }

    @Test
    void t102UploadRejectsMultiSchoolYearFileAndWritesNothing() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t102/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row r1 = sheet.getRow(4);
            r1.getCell(1).setCellValue("2024-2025");
            if (r1.getCell(2) == null) r1.createCell(2);
            if (r1.getCell(3) == null) r1.createCell(3);
            r1.getCell(2).setCellValue(14000);
            r1.getCell(3).setCellValue(15000);

            Row r2 = sheet.createRow(5);
            r2.createCell(0).setCellValue(2);
            r2.createCell(1).setCellValue("2025-2026");
            r2.createCell(2).setCellValue(14250);
            r2.createCell(3).setCellValue(15000);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t102_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t102/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class));
    }
}
