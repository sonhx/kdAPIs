package com.evidencevault;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class LegacyEvidenceMigrationTest {

    @Test
    void testParseSoNgayThang() {
        LegacyMetadataParser.ParsedDocMeta m1 = LegacyMetadataParser.parseSoNgayThang("42/NQ-HV ngày 25/11/2021");
        assertEquals("42/NQ-HV", m1.docNumber);
        assertEquals("2021-11-25", m1.issueDateIso);
        assertNull(m1.note);

        LegacyMetadataParser.ParsedDocMeta m2 = LegacyMetadataParser.parseSoNgayThang("2066/QĐ-HV, ngày 30/12/2022");
        assertEquals("2066/QĐ-HV", m2.docNumber);
        assertEquals("2022-12-30", m2.issueDateIso);

        LegacyMetadataParser.ParsedDocMeta m3 = LegacyMetadataParser.parseSoNgayThang("474/QĐ-HV ngày 19/6/2018");
        assertEquals("474/QĐ-HV", m3.docNumber);
        assertEquals("2018-06-19", m3.issueDateIso);

        // Excel serial date 42583 -> 2016-08-01
        LegacyMetadataParser.ParsedDocMeta mExcel = LegacyMetadataParser.parseSoNgayThang("42583");
        assertNull(mExcel.docNumber);
        assertEquals("2016-08-01", mExcel.issueDateIso);

        // Standalone ISO and DMY
        LegacyMetadataParser.ParsedDocMeta mIso = LegacyMetadataParser.parseSoNgayThang("2023-05-14");
        assertEquals("2023-05-14", mIso.issueDateIso);
        LegacyMetadataParser.ParsedDocMeta mDmy = LegacyMetadataParser.parseSoNgayThang("05/03/2020");
        assertEquals("2020-03-05", mDmy.issueDateIso);

        // Standalone doc number
        LegacyMetadataParser.ParsedDocMeta mDoc = LegacyMetadataParser.parseSoNgayThang("256/QĐ-HV");
        assertEquals("256/QĐ-HV", mDoc.docNumber);
        assertNull(mDoc.issueDateIso);

        // Free text / periods
        LegacyMetadataParser.ParsedDocMeta mPeriod = LegacyMetadataParser.parseSoNgayThang("2017-2022");
        assertNull(mPeriod.docNumber);
        assertNull(mPeriod.issueDateIso);
        assertEquals("2017-2022", mPeriod.note);

        LegacyMetadataParser.ParsedDocMeta mYear = LegacyMetadataParser.parseSoNgayThang("Năm 2020");
        assertNull(mYear.docNumber);
        assertEquals("Năm 2020", mYear.note);

        LegacyMetadataParser.ParsedDocMeta mFree = LegacyMetadataParser.parseSoNgayThang("Bản mô tả PM");
        assertNull(mFree.docNumber);
        assertEquals("Bản mô tả PM", mFree.note);
    }

    @Test
    void testResolveLegacyDisplayCode() {
        assertEquals("H1.01.01.01", LegacyMetadataParser.resolveLegacyDisplayCode("H1.01.01.01", "H9.99", "/kdgd/doc/1/mc/a.pdf", "FALLBACK"));
        assertEquals("H1.01.01.04-1", LegacyMetadataParser.resolveLegacyDisplayCode("", "H1.01.01.04-1", "/kdgd/doc/2019/mc/H1/a.pdf", "FALLBACK"));
        assertEquals("H1.01.01.10", LegacyMetadataParser.resolveLegacyDisplayCode(null, "  ", "/kdgd/doc/2036/mc/H1/01.01/H1.01.01.10_Nghị quyết.pdf", "FALLBACK"));
        assertEquals("LEGACY-99", LegacyMetadataParser.resolveLegacyDisplayCode("", "", "/kdgd/doc/no_code.pdf", "LEGACY-99"));
    }

    @Test
    void testInferCategoryCode() {
        assertEquals("QUY_DINH", LegacyMetadataParser.inferCategoryCode("Nghị quyết ban hành Chiến lược", "42/NQ-HV", ""));
        assertEquals("QUY_TRINH", LegacyMetadataParser.inferCategoryCode("Quy trình rà soát đề cương", "", ""));
        assertEquals("KHAO_SAT", LegacyMetadataParser.inferCategoryCode("Phiếu khảo sát ý kiến sinh viên", "", ""));
        assertEquals("CHUONG_TRINH", LegacyMetadataParser.inferCategoryCode("Chương trình giáo dục đại học ngành KT", "", ""));
        assertEquals("NHAN_SU", LegacyMetadataParser.inferCategoryCode("Phân công giảng dạy học kỳ 1", "", ""));
        assertEquals("CSVC", LegacyMetadataParser.inferCategoryCode("Hệ thống phần mềm Edusoft / Slink", "", ""));
        assertEquals("BAO_CAO", LegacyMetadataParser.inferCategoryCode("Báo cáo tổng kết công tác năm 2022", "", ""));
        assertEquals("KHAC", LegacyMetadataParser.inferCategoryCode("Tài liệu khác không phân loại", "", ""));
    }

    @Test
    void testInferVisibilityScope() {
        // SMART_DEFAULT
        assertEquals("INTERNAL_TTKT", LegacyMetadataParser.inferVisibilityScope("TT. KT &ĐBCLGD", "cs", "Báo cáo nội bộ", "SMART_DEFAULT"));
        assertEquals("INTERNAL_TTKT", LegacyMetadataParser.inferVisibilityScope("Học viện", "cs", "Bảng lương cán bộ 2024", "SMART_DEFAULT"));
        assertEquals("INSTITUTE_PUBLIC", LegacyMetadataParser.inferVisibilityScope("Hội đồng Học viện", "cs", "Nghị quyết chiến lược", "SMART_DEFAULT"));
        assertEquals("INSTITUTE_PUBLIC", LegacyMetadataParser.inferVisibilityScope("Bộ GD&ĐT", "cs", "Thông tư 04", "SMART_DEFAULT"));
        assertEquals("DEPT_ONLY", LegacyMetadataParser.inferVisibilityScope("Khoa TCKT", "kt", "Biên bản họp khoa", "SMART_DEFAULT"));

        // Explicit policies
        assertEquals("INTERNAL_TTKT", LegacyMetadataParser.inferVisibilityScope("Học viện", "cs", "Chiến lược", "ALL_INTERNAL_TTKT"));
        assertEquals("DEPT_ONLY", LegacyMetadataParser.inferVisibilityScope("Học viện", "cs", "Chiến lược", "ALL_DEPT_ONLY"));
        assertEquals("INTERNAL_TTKT", LegacyMetadataParser.inferVisibilityScope("TT. KT &ĐBCLGD", "cs", "Báo cáo", "ALL_DEPT_ONLY"));
        assertEquals("INSTITUTE_PUBLIC", LegacyMetadataParser.inferVisibilityScope("Khoa CNTT", "cntt", "Biên bản", "ALL_INSTITUTE_PUBLIC"));
    }

    @Test
    void testMatchOwnerOrgWithNfdAndAbbreviations() {
        // Simulate NFD decomposed string from SQL Server dbo.orgs.ten
        String nfdServiceCenter = Normalizer.normalize("Trung tâm Dịch vụ", Normalizer.Form.NFD);
        List<LegacyMetadataParser.OrgRecord> orgs = Arrays.asList(
            new LegacyMetadataParser.OrgRecord("1", "Văn phòng Học viện", "VPHV", "VPHV"),
            new LegacyMetadataParser.OrgRecord("2", "Khoa Quản trị kinh doanh 1", "QTKD1", ""),
            new LegacyMetadataParser.OrgRecord("3", "Phòng Giáo vụ", "PGV", ""),
            new LegacyMetadataParser.OrgRecord("4", nfdServiceCenter, "TTDV", "")
        );

        LegacyMetadataParser.OrgMatch m1 = LegacyMetadataParser.matchOwnerOrg("VPHV", orgs);
        assertTrue(m1.matched);
        assertEquals("1", m1.orgId);

        LegacyMetadataParser.OrgMatch m2 = LegacyMetadataParser.matchOwnerOrg("P. Giáo vụ", orgs);
        assertTrue(m2.matched);
        assertEquals("3", m2.orgId);

        LegacyMetadataParser.OrgMatch m3 = LegacyMetadataParser.matchOwnerOrg("K. QTKD", orgs);
        assertTrue(m3.matched);
        assertEquals("2", m3.orgId);

        // NFC input matches NFD org row
        LegacyMetadataParser.OrgMatch m4 = LegacyMetadataParser.matchOwnerOrg("Trung tâm Dịch vụ", orgs);
        assertTrue(m4.matched);
        assertEquals("4", m4.orgId);
        assertEquals("Trung tâm Dịch vụ", m4.orgName);

        LegacyMetadataParser.OrgMatch mMiss = LegacyMetadataParser.matchOwnerOrg("Cơ quan không tồn tại XYZ", orgs);
        assertFalse(mMiss.matched);
        assertNull(mMiss.orgId);
        assertEquals("Cơ quan không tồn tại XYZ", mMiss.orgName);
    }

    @Test
    void testPromoteLegacyProofDeduplicatesBySha256AndBackfillsOcr(@TempDir Path tempDir) throws Exception {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        byte[] content = "duplicate-legacy-pdf-bytes".getBytes(StandardCharsets.UTF_8);
        Path pdf = tempDir.resolve("doc.pdf");
        Files.write(pdf, content);
        String expectedHash = sha256Hex(content);

        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );

        // Not already linked by mcId
        when(mockJdbc.queryForList(contains("WHERE cl.legacy_mc_id = ?"), eq(501)))
            .thenReturn(Collections.emptyList());

        Map<String, Object> mcRow = new HashMap<>();
        mcRow.put("ID", 501);
        mcRow.put("ma_mc", "");
        mcRow.put("ma_mc_chung", "H1.01.01.04-1");
        mcRow.put("ten_mc", "Quy định dùng chung");
        mcRow.put("ten_file", "doc.pdf");
        mcRow.put("path", pdf.toAbsolutePath().toString());
        mcRow.put("so_ngay_thang", "42/NQ-HV ngày 25/11/2021");
        mcRow.put("noi_ban_hanh", "Học viện");
        mcRow.put("content", "Extracted OCR text from legacy proof");
        mcRow.put("kd_id", 2019);
        mcRow.put("doituong_kd", "cn_dpt");
        mcRow.put("f_id", 77);
        mcRow.put("is_locked", 1);
        when(mockEvidenceJdbc.queryForList(contains("FROM dbo.TBL_MINHCHUNG WHERE ID = ?"), eq(501)))
            .thenReturn(Collections.singletonList(mcRow));

        // Existing confidential asset has matching SHA-256 and empty OCR
        Map<String, Object> dupRow = new HashMap<>();
        dupRow.put("asset_uuid", "uuid-existing-secret");
        dupRow.put("asset_code", "EV-2026-0001");
        dupRow.put("current_file_id", 99L);
        dupRow.put("ocr_content", "");
        dupRow.put("visibility_scope", "INTERNAL_TTKT");
        dupRow.put("owner_org_id", "ORG_TTKT");
        dupRow.put("created_by", "200");
        when(mockJdbc.queryForList(contains("WHERE f.sha256_hash = ?"), eq(expectedHash)))
            .thenReturn(Collections.singletonList(dupRow));

        JSONObject res = service.promoteLegacyProofWithResult(normalUser, 501, "INSTITUTE_PUBLIC", Collections.emptyList(), "COPY", true);

        assertTrue(res.getBoolean("deduplicated"));
        assertTrue(res.getBoolean("confidential_match"));
        assertEquals("uuid-existing-secret", res.getString("asset_uuid"));
        assertNull(res.optJSONObject("detail"), "Must NOT leak confidential asset details to non-TTKT caller");

        // Verified: OCR was backfilled on existing asset
        verify(mockJdbc).update(contains("UPDATE dbo.evidence_vault_assets SET ocr_content = ?"),
            eq("Extracted OCR text from legacy proof"), eq("uuid-existing-secret"));

        // Verified: link created with resolved ma_mc_chung code and pinned_file_id because is_locked=1
        verify(mockJdbc).update(contains("INSERT INTO dbo.evidence_cycle_links"),
            eq("uuid-existing-secret"), eq(2019), eq("cn_dpt"), eq(77), eq("H1.01.01.04-1"),
            eq(99L), eq(501), anyString(), eq("100"), eq("Giang Vien"));

        // Verified: NO new asset inserted
        verify(mockJdbc, never()).update(contains("INSERT INTO dbo.evidence_vault_assets"), any(Object[].class));
    }

    @Test
    void testMigrationServicePermissionsAndAuditAndBackfill(@TempDir Path tempDir) throws Exception {
        LegacyEvidenceMigrationService migService = new LegacyEvidenceMigrationService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        EvidenceVaultService spyVault = spy(new EvidenceVaultService());

        ReflectionTestUtils.setField(spyVault, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(spyVault, "evidenceJdbcTemplate", mockEvidenceJdbc);
        ReflectionTestUtils.setField(migService, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(migService, "evidenceJdbcTemplate", mockEvidenceJdbc);
        ReflectionTestUtils.setField(migService, "vaultService", spyVault);

        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );
        VaultCallerContext ttktUser = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "Trung tâm Khảo thí & ĐBCLGD", true
        );

        // 1. Non-TTKT caller blocked with 403
        EvidenceVaultService.VaultAccessException ex1 = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> migService.startAuditJob(normalUser, Collections.emptyList())
        );
        assertEquals(403, ex1.getStatusCode());
        EvidenceVaultService.VaultAccessException ex2 = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> migService.startBackfillJob(normalUser, new JSONObject())
        );
        assertEquals(403, ex2.getStatusCode());

        // Prepare temp files: f1 & f2 identical content, f3 missing
        byte[] dupBytes = "same-pdf-payload".getBytes(StandardCharsets.UTF_8);
        Path f1 = tempDir.resolve("f1.pdf");
        Path f2 = tempDir.resolve("f2.pdf");
        Files.write(f1, dupBytes);
        Files.write(f2, dupBytes);
        Path missing = tempDir.resolve("missing.pdf");

        // Common stubs
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), any(Object[].class)))
            .thenReturn(Collections.emptyList());
        when(mockJdbc.queryForList(contains("SELECT id, ten, maDonVi, tenVietTat FROM dbo.orgs")))
            .thenReturn(Collections.emptyList());
        when(mockJdbc.queryForList(contains("SELECT DISTINCT f.sha256_hash"), eq(String.class)))
            .thenReturn(Collections.emptyList());
        when(mockJdbc.queryForList(contains("SELECT f.sha256_hash, CAST(a.asset_uuid")))
            .thenReturn(Collections.emptyList());
        when(mockJdbc.queryForList(contains("SELECT tag_id FROM dbo.document_tags"), eq(Integer.class)))
            .thenReturn(Collections.emptyList());

        // Audit aggregate row
        Map<String, Object> agg = new HashMap<>();
        agg.put("kd_id", 1);
        agg.put("doituong_kd", "cs");
        agg.put("FromYear", 2017);
        agg.put("ToYear", 2022);
        agg.put("standard_abbr", "MOET");
        agg.put("total_rows", 10);
        agg.put("with_path", 3);
        when(mockEvidenceJdbc.queryForList(contains("GROUP BY m.kd_id"), any(Object[].class))).thenReturn(Collections.singletonList(agg));

        List<Map<String, Object>> candidates = new ArrayList<>();
        candidates.add(makeLegacyRow(1, 1, "cs", "H1.01.01.01", "Doc A", f1.toAbsolutePath().toString(), "Học viện", "OCR A", 0, 2022));
        candidates.add(makeLegacyRow(2, 2024, "qtkd", "H1.01.01.02", "Doc A copy", f2.toAbsolutePath().toString(), "Khoa QTKD", "", 1, 2028));
        candidates.add(makeLegacyRow(3, 2024, "qtkd", "H1.01.01.03", "Missing Doc", missing.toAbsolutePath().toString(), "Khoa QTKD", "", 0, 2028));

        when(mockEvidenceJdbc.queryForList(contains("AND m.ID > ?"), eq(0))).thenReturn(candidates);
        when(mockEvidenceJdbc.queryForList(contains("ORDER BY CASE WHEN m.doituong_kd = 'cs'"), any(Object[].class))).thenReturn(candidates);

        // 2. Run dry-run audit
        migService.executeAuditJob(10L, Collections.emptyList());
        ArgumentCaptor<String> summaryCap = ArgumentCaptor.forClass(String.class);
        verify(mockJdbc).update(contains("summary_json = ?"),
            eq("COMPLETED"), eq(3), eq(1), eq(0), eq(0), eq(0), eq(0), eq(0),
            summaryCap.capture(), isNull(), eq(10L));

        JSONObject auditSummary = new JSONObject(summaryCap.getValue());
        assertEquals(10, auditSummary.getInt("total_active_rows"));
        assertEquals(7, auditSummary.getInt("placeholder_rows_skipped"));
        assertEquals(2, auditSummary.getInt("valid_file_rows"));
        assertEquals(1, auditSummary.getInt("missing_file_rows"));
        assertEquals(1, auditSummary.getInt("unique_sha256_count"));
        assertEquals(1, auditSummary.getInt("duplicate_rows_saved"));
        assertEquals(50.0, auditSummary.getDouble("dedup_ratio_pct"), 0.01);

        // 3. Run backfill (stub vault disk copy & asset code generation)
        doReturn("EV-2026-0001").when(spyVault).generateNextAssetCode();
        doAnswer(inv -> {
            JSONObject stored = new JSONObject();
            stored.put("file_id", 555L);
            stored.put("storage_path", "/kdgd/doc/vault/test/555.pdf");
            stored.put("sha256_hash", String.valueOf((Object) inv.getArgument(8)));
            return stored;
        }).when(spyVault).copyOrLinkFileIntoVault(anyString(), any(), anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(), anyString(), any());

        JSONObject opts = new JSONObject()
            .put("visibility_policy", "SMART_DEFAULT")
            .put("storage_mode", "COPY")
            .put("add_review_tags", false)
            .put("match_v17_documents", false);

        migService.executeBackfillJob(20L, ttktUser, opts);
        verify(mockJdbc).update(contains("summary_json = ?"),
            eq("COMPLETED"), eq(3), eq(1), eq(0), eq(1), eq(1), eq(2), eq(0),
            anyString(), isNull(), eq(20L));
        verify(spyVault, times(1)).copyOrLinkFileIntoVault(anyString(), any(), anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(), anyString(), any());

        // 4. Idempotent re-run: all 2 valid rows already linked -> 0 new assets, 0 new links
        Map<Integer, JSONObject> alreadyLinkedMap = new HashMap<>();
        alreadyLinkedMap.put(1, new JSONObject().put("asset_uuid", "u1").put("asset_code", "EV-2026-0001"));
        alreadyLinkedMap.put(2, new JSONObject().put("asset_uuid", "u1").put("asset_code", "EV-2026-0001"));
        doReturn(alreadyLinkedMap).when(spyVault).loadLinkedLegacyMcIdMap();

        migService.executeBackfillJob(21L, ttktUser, opts);
        verify(mockJdbc).update(contains("summary_json = ?"),
            eq("COMPLETED"), eq(3), eq(1), eq(2), eq(0), eq(0), eq(0), eq(0),
            anyString(), isNull(), eq(21L));
    }

    private static Map<String, Object> makeLegacyRow(
            int id, int kdId, String dt, String maMc, String title, String path, String issuer, String ocr, int locked, int toYear) {
        Map<String, Object> m = new HashMap<>();
        m.put("ID", id);
        m.put("kd_id", kdId);
        m.put("doituong_kd", dt);
        m.put("f_id", 10 + id);
        m.put("ma_mc", maMc);
        m.put("ma_mc_chung", "");
        m.put("ten_mc", title);
        m.put("ten_file", title + ".pdf");
        m.put("path", path);
        m.put("so_ngay_thang", "42/NQ-HV ngày 25/11/2021");
        m.put("noi_ban_hanh", issuer);
        m.put("content", ocr);
        m.put("is_locked", locked);
        m.put("ToYear", toYear);
        m.put("has_ocr", ocr != null && !ocr.isBlank() ? 1 : 0);
        return m;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
