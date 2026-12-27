package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KpiT104ControllerTest {

    private KpiT104Controller.MajorRow major(String campus, String facultyGroup, String code, String name, int total, int early) {
        KpiT104Controller.MajorRow m = new KpiT104Controller.MajorRow();
        m.campus = campus;
        m.facultyGroup = facultyGroup;
        m.majorCode = code;
        m.majorName = name;
        m.totalCohortStudents = total;
        m.earlyGraduatedStudents = early;
        m.rate = total > 0 ? KpiT103Controller.round2(early * 100.0 / total) : 0.0;
        return m;
    }

    @Test
    void dynamicTemplateHasTwoCampusSheetsSixColumnsAndParsesRoundTrip() throws Exception {
        List<KpiT103Controller.ProgramItem> programs = Arrays.asList(
            new KpiT103Controller.ProgramItem("7480201", "Ngành Công nghệ thông tin", "KY_THUAT"),
            new KpiT103Controller.ProgramItem("7480201", "Chương trình Công nghệ thông tin hệ CLC", "KY_THUAT"),
            new KpiT103Controller.ProgramItem("7340101", "Ngành Quản trị kinh doanh", "KINH_TE"),
            new KpiT103Controller.ProgramItem("7340115", "Ngành Marketing", "KINH_TE")
        );

        byte[] bytes = KpiT104Controller.buildDynamicTemplateWorkbook(programs);
        assertTrue(bytes.length > 0);

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            Sheet hn = wb.getSheet("HN");
            assertNotNull(hn);
            assertNotNull(wb.getSheet("HCM"));
            assertNotNull(wb.getSheet("Huongdan"));

            Row header = hn.getRow(3);
            assertNotNull(header);
            assertEquals(6, header.getLastCellNum());
            assertEquals("Tổng SV khóa học", header.getCell(4).getStringCellValue());
            for (int c = 0; c < header.getLastCellNum(); c++) {
                String h = header.getCell(c).getStringCellValue();
                assertFalse(h.contains("%") || h.toLowerCase().contains("tỷ lệ"));
                assertFalse(h.toLowerCase().contains("ghi chú"));
            }

            // Fill counts on HN (data starts at Row 5 / index 4)
            hn.getRow(4).getCell(4).setCellValue(730);
            hn.getRow(4).getCell(5).setCellValue(28);

            hn.getRow(5).getCell(4).setCellValue(184);
            hn.getRow(5).getCell(5).setCellValue(12);

            // Row 7 (QTKD) left blank -> skipped
            hn.getRow(7).getCell(4).setCellValue(280);
            hn.getRow(7).getCell(5).setCellValue(14);

            // Add custom program + manual "Tổng cộng" footer that must be ignored
            Row customRow = hn.getRow(8);
            customRow.getCell(1).setCellValue("7480199");
            customRow.getCell(2).setCellValue("Ngành mới");
            customRow.getCell(3).setCellValue("Khối Kỹ thuật");
            customRow.getCell(4).setCellValue(86);
            customRow.getCell(5).setCellValue(5);

            Row footerRow = hn.createRow(12);
            footerRow.createCell(2).setCellValue("Tổng cộng");
            footerRow.createCell(4).setCellValue(9999);
            footerRow.createCell(5).setCellValue(9999);

            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            KpiT104Controller.SheetData parsed = KpiT104Controller.parseSheet(hn, eval, "HN");

            assertEquals(4, parsed.majors.size());
            // Technical = 730 + 184 + 86 = 1000 total, 28 + 12 + 5 = 45 early -> 4.50%
            assertEquals(1000, parsed.technical.totalCohortStudents);
            assertEquals(45, parsed.technical.earlyGraduatedStudents);
            assertEquals(4.5, parsed.technical.rate, 0.001);

            // Economics = 280 total, 14 early -> 5.00%
            assertEquals(280, parsed.economics.totalCohortStudents);
            assertEquals(14, parsed.economics.earlyGraduatedStudents);
            assertEquals(5.0, parsed.economics.rate, 0.001);
        }
    }

    @Test
    void combineTwoBatchesPreservesSameCodeTracksAndAvoidsDoubleCounting() {
        KpiT104Controller.BatchSnapshot dot1 = new KpiT104Controller.BatchSnapshot("DOT_1");
        dot1.hnTechnical = new KpiT104Controller.FacultyGroupStats(914, 40);
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 730, 28));
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Chương trình Công nghệ thông tin hệ CLC", 184, 12));

        KpiT104Controller.BatchSnapshot dot2 = new KpiT104Controller.BatchSnapshot("DOT_2");
        // Make-up 5 early CNTT students (even with 730 baseline repeated) + Economics batch
        dot2.hnTechnical = new KpiT104Controller.FacultyGroupStats(730, 5);
        dot2.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 730, 5));
        dot2.hnEconomics = new KpiT104Controller.FacultyGroupStats(895, 36);
        dot2.majors.add(major("HN", "KINH_TE", "7340101", "Ngành Quản trị kinh doanh", 895, 36));

        KpiT104Controller.CombinedResult combined = KpiT104Controller.combineBatches(Arrays.asList(dot1, dot2));

        assertEquals(3, combined.majors.size());
        assertEquals(914, combined.hnTechnical.totalCohortStudents);
        assertEquals(45, combined.hnTechnical.earlyGraduatedStudents);
        assertEquals(895, combined.hnEconomics.totalCohortStudents);
        assertEquals(36, combined.hnEconomics.earlyGraduatedStudents);
        assertEquals(1809, combined.allTotal.totalCohortStudents);
        assertEquals(81, combined.allTotal.earlyGraduatedStudents);
        assertEquals(4.48, combined.allTotal.rate, 0.001);
        assertTrue(combined.warnings.isEmpty());
    }

    @Test
    void combineWarnsWhenEarlyGraduatesExceedCohortTotal() {
        KpiT104Controller.BatchSnapshot dot1 = new KpiT104Controller.BatchSnapshot("DOT_1");
        dot1.hnTechnical = new KpiT104Controller.FacultyGroupStats(100, 60);
        dot1.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 100, 60));

        KpiT104Controller.BatchSnapshot dot2 = new KpiT104Controller.BatchSnapshot("DOT_2");
        dot2.hnTechnical = new KpiT104Controller.FacultyGroupStats(100, 65);
        dot2.majors.add(major("HN", "KY_THUAT", "7480201", "Ngành Công nghệ thông tin", 100, 65));

        KpiT104Controller.CombinedResult combined = KpiT104Controller.combineBatches(Arrays.asList(dot1, dot2));
        assertFalse(combined.warnings.isEmpty());
    }

    @Test
    void singleBatchPreservesExactTotals() {
        KpiT104Controller.BatchSnapshot dot1 = new KpiT104Controller.BatchSnapshot("DOT_1");
        dot1.fileName = "t104.xlsx";
        dot1.hnTechnical = new KpiT104Controller.FacultyGroupStats(1000, 35);
        dot1.hnEconomics = new KpiT104Controller.FacultyGroupStats(500, 10);

        KpiT104Controller.CombinedResult combined = KpiT104Controller.combineBatches(Collections.singletonList(dot1));
        assertEquals(1500, combined.allTotal.totalCohortStudents);
        assertEquals(45, combined.allTotal.earlyGraduatedStudents);
        assertEquals(3.0, combined.allTotal.rate, 0.001);
        assertTrue(combined.calcNote.contains("t104.xlsx"));
    }

    @Test
    void shortTemplateHasThreeColumnsWithoutSttAndUpdatedHeader() throws Exception {
        byte[] bytes = KpiT104Controller.buildShortTemplateWorkbook("2025-2026");
        assertTrue(bytes.length > 0);

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            Sheet tongHop = wb.getSheet("TongHop");
            assertNotNull(tongHop);

            Row header = tongHop.getRow(3);
            assertNotNull(header);
            assertEquals(3, header.getLastCellNum());
            assertEquals("Năm học", header.getCell(0).getStringCellValue());
            assertEquals("Số SV học vượt tiến độ", header.getCell(1).getStringCellValue());
            assertEquals("Tổng SV khóa học", header.getCell(2).getStringCellValue());

            Row dataRow = tongHop.getRow(4);
            assertNotNull(dataRow);
            assertEquals("2025-2026", dataRow.getCell(0).getStringCellValue());

            Sheet guide = wb.getSheet("Huongdan");
            assertNotNull(guide);
            StringBuilder sb = new StringBuilder();
            for (Row r : guide) {
                for (Cell c : r) {
                    if (c.getCellType() == CellType.STRING) {
                        sb.append(c.getStringCellValue()).append('\n');
                    }
                }
            }
            String guideText = sb.toString();
            assertTrue(guideText.contains("Cột B — Số SV học vượt tiến độ"));
            assertTrue(guideText.contains("Cột C — Tổng SV khóa học"));
            assertFalse(guideText.contains("SV hoàn thành CTĐT sớm"));
        }
    }

    @Test
    void downloadTemplateLongFormReturnsShortStructureWithLongProfile() throws Exception {
        KpiT104Controller controller = new KpiT104Controller();
        var response = controller.downloadTemplate(true, "SCHOOLYEAR_2025-2026");
        assertEquals(200, response.getStatusCode().value());
        byte[] bytes = response.getBody();
        assertNotNull(bytes);
        assertTrue(bytes.length > 0);

        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        assertNotNull(meta);
        assertEquals("LONG", meta.profile);
        assertTrue(meta.kpiCodes.contains("T1.04"));

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            Sheet tongHop = wb.getSheet("TongHop");
            assertNotNull(tongHop);
            assertNotNull(wb.getSheet("Huongdan"));

            Row header = tongHop.getRow(3);
            assertNotNull(header);
            assertEquals(3, header.getLastCellNum());
            assertEquals("Năm học", header.getCell(0).getStringCellValue());
            assertEquals("Số SV học vượt tiến độ", header.getCell(1).getStringCellValue());
            assertEquals("Tổng SV khóa học", header.getCell(2).getStringCellValue());
        }
    }
}
