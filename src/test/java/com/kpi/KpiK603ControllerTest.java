package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiK603ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiK603Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void shortFormTemplateHasTwoSheetsThreeColumnsAndNoFormulas() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/k603/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet summarySheet = wb.getSheetAt(0);
            assertEquals(
                "Biểu mẫu nhập liệu KPI K6.03 — TỶ LỆ KHOA / BỘ MÔN ĐƯỢC ĐÁNH GIÁ NỘI BỘ",
                summarySheet.getRow(1).getCell(0).getStringCellValue()
            );

            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Tổng số Khoa / Bộ môn", header.getCell(1).getStringCellValue());
            assertEquals("Số đơn vị được đánh giá", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getStringCellValue().isEmpty());

            for (int r = 0; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }
        }
    }

    @Test
    void longFormTemplateHasThreeSheetsAndUpdatedTongHopFormulas() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/k603/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Danh sach Khoa - Bo mon", wb.getSheetName(0));
            assertEquals("Tong hop", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));

            Sheet detailSheet = wb.getSheet("Danh sach Khoa - Bo mon");
            Row dHeader = detailSheet.getRow(3);
            assertNotNull(dHeader);
            assertEquals("STT", dHeader.getCell(0).getStringCellValue());
            assertEquals("Năm / Kỳ", dHeader.getCell(1).getStringCellValue());
            assertEquals("Tên Khoa / Bộ môn", dHeader.getCell(2).getStringCellValue());
            assertEquals("Trạng thái đánh giá nội bộ", dHeader.getCell(3).getStringCellValue());
            assertTrue(dHeader.getCell(4) == null || dHeader.getCell(4).getStringCellValue().isEmpty());

            Sheet summarySheet = wb.getSheet("Tong hop");
            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Tổng số Khoa / Bộ môn", header.getCell(1).getStringCellValue());
            assertEquals("Số đơn vị được đánh giá", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getStringCellValue().isEmpty());

            Row row5 = summarySheet.getRow(4);
            assertNotNull(row5);
            assertEquals(CellType.FORMULA, row5.getCell(1).getCellType());
            assertTrue(row5.getCell(1).getCellFormula().contains("COUNTIFS"));
            assertTrue(row5.getCell(1).getCellFormula().contains("$C$5:$C$64"));
            assertTrue(row5.getCell(1).getCellFormula().contains("A5"));
            assertEquals(CellType.FORMULA, row5.getCell(2).getCellType());
            assertTrue(row5.getCell(2).getCellFormula().contains("COUNTIFS"));
            assertTrue(row5.getCell(2).getCellFormula().contains("$D$5:$D$64"));
            assertTrue(row5.getCell(2).getCellFormula().contains("A5"));
        }
    }

    @Test
    void uploadShortFormSummaryPersistsAggregatedCountsAndIgnoresHuongdan() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/k603/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet summarySheet = wb.getSheet("Tong hop");
            Row row5 = summarySheet.getRow(4);
            row5.getCell(0).setCellValue("2026");
            row5.createCell(1).setCellValue(20);
            row5.createCell(2).setCellValue(18);
            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_k603_internal_audit_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_units", args[4]);
                m.put("evaluated_units", args[5]);
                m.put("not_evaluated_units", args[6]);
                m.put("evaluation_rate", args[7]);
                m.put("source_mode", args[8]);
                m.put("validation_status", args[9]);
                m.put("notes", args[10]);
                m.put("file_name", args[11]);
                m.put("uploaded_by", args[12]);
                m.put("uploaded_at", "2026-12-25 10:00:00");
                m.put("updated_at", "2026-12-25 10:00:00");
                m.put("batch_id", args[13]);
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k603_internal_audit_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k603_internal_audit_details"), anyString()))
            .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/k603/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(90.0, json.getDouble("active_value"), 0.01);
        assertEquals(1, savedSummary.size());
        assertEquals(20, savedSummary.get(0).get("total_units"));
        assertEquals(18, savedSummary.get(0).get("evaluated_units"));
        assertEquals(2, savedSummary.get(0).get("not_evaluated_units"));
        assertEquals(0, BigDecimal.valueOf(90.0).compareTo((BigDecimal) savedSummary.get(0).get("evaluation_rate")));
    }

    @Test
    void uploadLongFormDetailSheetAggregatesEvaluatedUnits() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/k603/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet detailSheet = wb.getSheet("Danh sach Khoa - Bo mon");
            Row r5 = detailSheet.getRow(4);
            r5.getCell(1).setCellValue("2026");
            r5.getCell(2).setCellValue("Khoa Công nghệ thông tin");
            r5.getCell(3).setCellValue("Đã đánh giá");

            Row r6 = detailSheet.getRow(5);
            r6.getCell(1).setCellValue("2026");
            r6.getCell(2).setCellValue("Khoa Điện tử Viễn thông");
            r6.getCell(3).setCellValue("Chưa đánh giá");

            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_k603_internal_audit_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_units", args[4]);
                m.put("evaluated_units", args[5]);
                m.put("not_evaluated_units", args[6]);
                m.put("evaluation_rate", args[7]);
                m.put("source_mode", args[8]);
                m.put("validation_status", args[9]);
                m.put("notes", args[10]);
                m.put("file_name", args[11]);
                m.put("uploaded_by", args[12]);
                m.put("uploaded_at", "2026-12-25 10:00:00");
                m.put("updated_at", "2026-12-25 10:00:00");
                m.put("batch_id", args[13]);
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.batchUpdate(startsWith("INSERT INTO dbo.kpi_k603_internal_audit_details"), any(BatchPreparedStatementSetter.class)))
            .thenReturn(new int[]{1, 1});
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k603_internal_audit_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k603_internal_audit_details"), anyString()))
            .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_k603_danh_gia_noi_bo_khoa_bo_mon_long.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/k603/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(50.0, json.getDouble("active_value"), 0.01);
        assertEquals(1, savedSummary.size());
        assertEquals(2, savedSummary.get(0).get("total_units"));
        assertEquals(1, savedSummary.get(0).get("evaluated_units"));
        assertEquals(1, savedSummary.get(0).get("not_evaluated_units"));
        org.mockito.ArgumentCaptor<BatchPreparedStatementSetter> setterCaptor =
                org.mockito.ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("INSERT INTO dbo.kpi_k603_internal_audit_details"), setterCaptor.capture());

        java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
        setterCaptor.getValue().setValues(ps, 0);
        verify(ps).setNull(4, java.sql.Types.NVARCHAR);
        verify(ps).setString(5, "Khoa Công nghệ thông tin");
        verify(ps).setString(6, "Khoa");
        verify(ps).setBoolean(7, true);
    }
}
