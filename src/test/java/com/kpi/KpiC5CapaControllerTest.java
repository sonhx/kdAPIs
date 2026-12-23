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
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiC5CapaControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private KpiC5CapaController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void separateTemplatesDownloadForC501C502C503() throws Exception {
        for (String[] spec : new String[][] {
                {"C5.01", "C5.01 - So CAPA mo", "mau_c501_so_capa_mo.xlsx"},
                {"C5.02", "C5.02 - CAPA dung han", "mau_c502_capa_khep_vong_dung_han.xlsx"},
                {"C5.03", "C5.03 - De xuat phe duyet", "mau_c503_de_xuat_cai_tien_phe_duyet.xlsx"}
        }) {
            MvcResult res = mockMvc.perform(get("/kpi/c5capa/template/separate").param("kpi_code", spec[0]))
                    .andExpect(status().isOk())
                    .andReturn();
            assertTrue(res.getResponse().getHeader("Content-Disposition").contains(spec[2]));
            try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
                assertEquals(2, wb.getNumberOfSheets());
                assertEquals(spec[1], wb.getSheetName(0));
                assertEquals("Huongdan", wb.getSheetName(1));
            }
        }
    }

    @Test
    void separateUploadC501UpdatesOnlyC501AndPreservesOtherMetrics() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/c5capa/template/separate").param("kpi_code", "C5.01"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("2025-2026");
            row.getCell(2).setCellValue(24);
            row.getCell(3).setCellValue("Test C5.01");
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> existingId = Map.of("id", 7L);
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 7L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("report_period_label", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_capa_opened", 24);
        dbRow.put("completed_on_time_count", 18);
        dbRow.put("completed_late_count", 2);
        dbRow.put("open_count", 4);
        dbRow.put("on_time_rate", 75.0);
        dbRow.put("approved_count", 20);
        dbRow.put("approval_rate", 83.33);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("notes", "Test C5.01");
        dbRow.put("file_name", "mau_c501_so_capa_mo.xlsx");
        dbRow.put("batch_id", "b-1");
        dbRow.put("uploaded_at", "2026-12-23T10:00:00");

        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_c5_capa_summary WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(List.of(existingId));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c5_capa_summary ORDER BY")))
                .thenReturn(List.of(dbRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c5_capa_details WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
                "file", "mau_c501_so_capa_mo.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledBytes);

        MvcResult res = mockMvc.perform(multipart("/kpi/c5capa/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "C5.01")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andReturn();

        String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"status\":\"SUCCESS\""), body);
        assertTrue(body.contains("\"kpi_code\":\"C5.01\""), body);
        assertTrue(body.contains("24 hồ sơ CAPA mở (C5.01)"), body);
        verify(jdbcTemplate).update(
                contains("SET report_period_label = ?, total_capa_opened = ?"),
                eq("2025-2026"), eq(24), eq("EXCEL_UPLOAD"), anyString(), eq("mau_c501_so_capa_mo.xlsx"), isNull(), anyString(), eq(7L));
        verify(jdbcTemplate, never()).queryForObject(contains("kpi_definitions"), eq(Integer.class), eq("C5.02"));
        verify(jdbcTemplate, never()).queryForObject(contains("kpi_definitions"), eq(Integer.class), eq("C5.03"));
    }

    @Test
    void separateUploadRejectsWrongTemplateBetweenC501AndC503() throws Exception {
        byte[] c503Bytes = mockMvc.perform(get("/kpi/c5capa/template/separate").param("kpi_code", "C5.03"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        MockMultipartFile file = new MockMultipartFile(
                "file", "mau_c503_de_xuat_cai_tien_phe_duyet.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", c503Bytes);

        MvcResult res = mockMvc.perform(multipart("/kpi/c5capa/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "C5.01")
                        .param("separate", "true"))
                .andExpect(status().isBadRequest())
                .andReturn();

        assertTrue(res.getResponse().getContentAsString().contains("C5.01"));
    }

    @Test
    void separateManualSaveC503SyncsOnlyC503() throws Exception {
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 9L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("report_period_label", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_capa_opened", 25);
        dbRow.put("completed_on_time_count", 0);
        dbRow.put("completed_late_count", 0);
        dbRow.put("open_count", 25);
        dbRow.put("on_time_rate", 0.0);
        dbRow.put("approved_count", 20);
        dbRow.put("approval_rate", 80.0);
        dbRow.put("source_mode", "MANUAL_DIRECT");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp");
        dbRow.put("batch_id", "b-2");
        dbRow.put("uploaded_at", "2026-12-23T10:00:00");

        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_c5_capa_summary WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c5_capa_summary ORDER BY")))
                .thenReturn(List.of(dbRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c5_capa_details WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());

        String payload = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"kpi_code\":\"C5.03\",\"separate\":true,\"total_capa_opened\":25,\"approved_count\":20}";
        MvcResult res = mockMvc.perform(post("/kpi/c5capa/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andReturn();

        String body = res.getResponse().getContentAsString();
        assertTrue(body.contains("\"status\":\"SUCCESS\""));
        assertTrue(body.contains("\"kpi_code\":\"C5.03\""));
        assertTrue(body.contains("\"active_value\":80"));
        verify(jdbcTemplate, never()).queryForObject(contains("kpi_definitions"), eq(Integer.class), eq("C5.01"));
        verify(jdbcTemplate, never()).queryForObject(contains("kpi_definitions"), eq(Integer.class), eq("C5.02"));
    }
}
