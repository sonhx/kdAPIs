package com.kpi;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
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
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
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
class KpiN307ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiN307Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void defaultTemplateIsShortFormWithoutDetailSheet() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/n307/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertNull(wb.getSheet("Danh sach sang che"));

            Sheet ws = wb.getSheet("Tong hop");
            assertEquals(
                    "Biểu mẫu nhập liệu KPI N3.07 — SỐ SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP",
                    ws.getRow(1).getCell(0).getStringCellValue()
            );
            assertEquals("STT", ws.getRow(3).getCell(0).getStringCellValue());
            assertEquals("Năm", ws.getRow(3).getCell(1).getStringCellValue());
            assertEquals("Tổng số sáng chế, giải pháp hữu ích được cấp", ws.getRow(3).getCell(2).getStringCellValue());
            Cell d4 = ws.getRow(3).getCell(3);
            assertTrue(d4 == null || d4.getCellType() == CellType.BLANK);

            Cell c5 = ws.getRow(4).getCell(2);
            assertTrue(c5 == null || c5.getCellType() == CellType.BLANK);
        }
    }

    @Test
    void templateContainsDetailSummaryAndHuongDanTabs() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/n307/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Danh sach sang che", wb.getSheetName(0));
            assertEquals("Tong hop", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));
        }
    }

    @Test
    void uploadShortFormSummarySheetSucceeds() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/n307/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet summarySheet = wb.getSheet("Tong hop");
            Row r5 = summarySheet.getRow(4);
            (r5.getCell(1) != null ? r5.getCell(1) : r5.createCell(1)).setCellValue("2025");
            (r5.getCell(2) != null ? r5.getCell(2) : r5.createCell(2)).setCellValue(4);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 3L);
        summaryRow.put("period_code", "ANNUAL_2025");
        summaryRow.put("report_period_label", "2025");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_granted", 4);
        summaryRow.put("patent_count", 0);
        summaryRow.put("utility_solution_count", 0);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("notes", "");
        summaryRow.put("file_name", "n307_short_2025.xlsx");
        summaryRow.put("batch_id", "batch-3");
        summaryRow.put("uploaded_at", "2026-12-25T11:30:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_summary")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_details"), eq("ANNUAL_2025")))
                .thenReturn(Collections.emptyList());

        MockMultipartFile multipart = new MockMultipartFile(
                "file",
                "n307_short_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/n307/upload")
                        .file(multipart)
                        .param("period", "ANNUAL_2025"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.parsed_period_count").value(1))
                .andExpect(jsonPath("$.parsed_detail_count").value(0))
                .andExpect(jsonPath("$.active_value").value(4));

        verify(jdbcTemplate).update(
                contains("INSERT INTO dbo.kpi_n307_patent_summary"),
                eq("ANNUAL_2025"),
                eq("2025"),
                eq(1),
                eq(4),
                eq(0),
                eq(0),
                eq("EXCEL_UPLOAD"),
                eq("OK"),
                anyString(),
                eq("n307_short_2025.xlsx"),
                isNull(),
                anyString()
        );
    }

    @Test
    void uploadParsesInventionsDeduplicatesPatentNumberAndReturnsSuccess() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/n307/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet detailSheet = wb.getSheet("Danh sach sang che");

            // Row 1: Sáng chế
            Row r1 = detailSheet.getRow(4);
            r1.getCell(1).setCellValue("2025");
            r1.getCell(2).setCellValue("Hệ thống giám sát mạng 5G thông minh");
            r1.getCell(3).setCellValue("Sáng chế");
            r1.getCell(4).setCellValue("VN-1-0041234");
            r1.getCell(6).setCellValue("15/05/2025");
            r1.getCell(7).setCellValue("TS. Nguyễn Văn A, ThS. Trần Thị B");
            r1.getCell(8).setCellValue("Khoa Viễn thông 1");
            r1.getCell(9).setCellValue("Học viện CNBCVT");

            // Row 2: Giải pháp hữu ích
            Row r2 = detailSheet.getRow(5);
            r2.getCell(1).setCellValue("2025");
            r2.getCell(2).setCellValue("Thiết bị cảm biến IoT tiết kiệm năng lượng");
            r2.getCell(3).setCellValue("Giải pháp hữu ích");
            r2.getCell(4).setCellValue("VN-2-0003456");
            r2.getCell(6).setCellValue("20/08/2025");
            r2.getCell(7).setCellValue("PGS.TS. Lê Văn C");
            r2.getCell(8).setCellValue("Khoa Kỹ thuật Điện tử 1");

            // Row 3: Duplicate patent number of Row 1 (should be deduplicated)
            Row r3 = detailSheet.getRow(6);
            r3.getCell(1).setCellValue("2025");
            r3.getCell(2).setCellValue("Hệ thống giám sát mạng 5G thông minh (trùng)");
            r3.getCell(3).setCellValue("Sáng chế");
            r3.getCell(4).setCellValue("VN-1-0041234");
            r3.getCell(7).setCellValue("TS. Nguyễn Văn A");

            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 1L);
        summaryRow.put("period_code", "ANNUAL_2025");
        summaryRow.put("report_period_label", "2025");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_granted", 2);
        summaryRow.put("patent_count", 1);
        summaryRow.put("utility_solution_count", 1);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("notes", "");
        summaryRow.put("file_name", "patents_2025.xlsx");
        summaryRow.put("batch_id", "batch-1");
        summaryRow.put("uploaded_at", "2026-12-01T11:00:00");

        Map<String, Object> detailRow1 = new LinkedHashMap<>();
        detailRow1.put("id", 10L);
        detailRow1.put("period_code", "ANNUAL_2025");
        detailRow1.put("report_period_label", "2025");
        detailRow1.put("row_order", 1);
        detailRow1.put("invention_name", "Hệ thống giám sát mạng 5G thông minh");
        detailRow1.put("ip_type", "Sáng chế");
        detailRow1.put("patent_number", "VN-1-0041234");
        detailRow1.put("authors", "TS. Nguyễn Văn A, ThS. Trần Thị B");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_summary")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_details"), eq("ANNUAL_2025")))
                .thenReturn(List.of(detailRow1));
        when(jdbcTemplate.batchUpdate(contains("INSERT INTO dbo.kpi_n307_patent_details"), any(BatchPreparedStatementSetter.class)))
                .thenReturn(new int[]{1, 1});

        MockMultipartFile multipart = new MockMultipartFile(
                "file",
                "patents_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/n307/upload")
                        .file(multipart)
                        .param("period", "ANNUAL_2025"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.parsed_period_count").value(1))
                .andExpect(jsonPath("$.parsed_detail_count").value(2))
                .andExpect(jsonPath("$.active_value").value(2));
    }

    @Test
    void saveDirectManualCountSucceeds() throws Exception {
        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 2L);
        summaryRow.put("period_code", "ANNUAL_2026");
        summaryRow.put("report_period_label", "2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_granted", 5);
        summaryRow.put("patent_count", 3);
        summaryRow.put("utility_solution_count", 2);
        summaryRow.put("source_mode", "MANUAL_DIRECT");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("notes", "Báo cáo nhanh P. QLKHCN");
        summaryRow.put("file_name", "Nhập trực tiếp");
        summaryRow.put("batch_id", "batch-2");
        summaryRow.put("uploaded_at", "2026-12-01T11:10:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_summary")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n307_patent_details"), eq("ANNUAL_2026")))
                .thenReturn(Collections.emptyList());

        String payload = """
            {
              "period": "ANNUAL_2026",
              "total_granted": 5,
              "patent_count": 3,
              "utility_solution_count": 2,
              "notes": "Báo cáo nhanh P. QLKHCN"
            }
            """;

        mockMvc.perform(post("/kpi/n307/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(5))
                .andExpect(jsonPath("$.active_row.source_mode").value("MANUAL_DIRECT"));
    }

    @Test
    void saveDirectManualCountRejectsNegativeNumber() throws Exception {
        String payload = """
            {
              "period": "ANNUAL_2026",
              "total_granted": -1
            }
            """;

        mockMvc.perform(post("/kpi/n307/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }
}
