package com.evidencevault;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class EvidenceVaultLogicTest {

    @Test
    void testVisibilityScopePermissions() {
        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );
        VaultCallerContext sameOrgPeer = new VaultCallerContext(
            "101", 101, "peer@ptit.edu.vn", "Peer", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );
        VaultCallerContext otherOrgUser = new VaultCallerContext(
            "102", 102, "other@ptit.edu.vn", "Other", "CHUYEN_VIEN", false, "ORG_DT", "Khoa Dien tu", false
        );
        VaultCallerContext ttktUser = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "Trung tâm Khảo thí & ĐBCLGD", true
        );
        VaultCallerContext adminUser = new VaultCallerContext(
            "1", 1, "admin@ptit.edu.vn", "Admin", "ADMIN", true, "ORG_ADM", "Admin", true
        );

        // INSTITUTE_PUBLIC -> visible to all
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(normalUser, "INSTITUTE_PUBLIC", "ORG_DT", "102"));

        // DEPT_ONLY -> visible to owner, same org, TTKT, Admin; hidden from other org
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(normalUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(sameOrgPeer, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(otherOrgUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(ttktUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(adminUser, "DEPT_ONLY", "ORG_CNTT", "100"));

        // INTERNAL_TTKT -> visible ONLY to TTKT / Admin
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(normalUser, "INTERNAL_TTKT", "ORG_CNTT", "100"));
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(otherOrgUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(ttktUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(adminUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));

        // Modify rules: non-TTKT cannot modify INTERNAL_TTKT even if creator matches
        assertFalse(EvidenceVaultAuthHelper.canModifyAsset(normalUser, "100", "INTERNAL_TTKT", "ORG_CNTT"));
        assertTrue(EvidenceVaultAuthHelper.canModifyAsset(ttktUser, "100", "INTERNAL_TTKT", "ORG_CNTT"));
        assertTrue(EvidenceVaultAuthHelper.canModifyAsset(normalUser, "100", "INSTITUTE_PUBLIC", "ORG_CNTT"));
        assertFalse(EvidenceVaultAuthHelper.canModifyAsset(otherOrgUser, "100", "INSTITUTE_PUBLIC", "ORG_CNTT"));
    }

    @Test
    void testComputeIsTtktOrAdmin() {
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("ADMIN", false, "x@ptit.edu.vn", "Khoa CNTT"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CAN_BO_DBCL", false, "x@ptit.edu.vn", "Phòng Đào tạo"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", false, "x@ptit.edu.vn", "Trung tâm Khảo thí & ĐBCLGD"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", true, "x@ptit.edu.vn", "Khoa CNTT"));
        assertFalse(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", false, "gv@ptit.edu.vn", "Khoa Công nghệ thông tin"));
    }

    @Test
    void testDynamicCodeGenerator() {
        assertEquals("AUN_QA", DynamicCodeGenerator.detectPattern("AUN-QA", "AUN-QA v4.0"));
        assertEquals("ASIIN", DynamicCodeGenerator.detectPattern("", "ASIIN ESG 2024"));
        assertEquals("QAA", DynamicCodeGenerator.detectPattern("QAA-IPA", ""));
        assertEquals("MOET", DynamicCodeGenerator.detectPattern("TT04", "Thông tư 04/2025"));

        // MOET sequential
        List<String> moetExisting = Arrays.asList("H1.01.01.01", "H1.01.01.02", "H1.01.02.01");
        assertEquals("H1.01.01.03", DynamicCodeGenerator.suggestNextCode("MOET", "1.1", "01.01", moetExisting));

        // AUN-QA sequential (recognizes legacy space-separated codes, emits hyphenated whitespace-free code)
        List<String> aunExisting = Arrays.asList("Exhibit 1.1.1", "Exhibit-1.1.2");
        assertEquals("Exhibit-1.1.3", DynamicCodeGenerator.suggestNextCode("AUN_QA", "1.1", "01.01", aunExisting));

        // ASIIN sequential (recognizes legacy space-separated codes, emits hyphenated whitespace-free code)
        List<String> asiinExisting = Arrays.asList("Appendix 1", "Appendix-2");
        assertEquals("Appendix-3", DynamicCodeGenerator.suggestNextCode("ASIIN", "1.1", "01.01", asiinExisting));

        // QAA sequential
        List<String> qaaExisting = Arrays.asList("EV01", "EV02", "EV09");
        assertEquals("EV10", DynamicCodeGenerator.suggestNextCode("QAA", "1.1", "01.01", qaaExisting));

        // Empty list
        assertEquals("H2.02.03.01", DynamicCodeGenerator.suggestNextCode("MOET", "2.3", "02.03", Collections.emptyList()));
        assertEquals("Exhibit-3.2.1", DynamicCodeGenerator.suggestNextCode("AUN_QA", "3.2", "", Collections.emptyList()));
        assertEquals("EV01", DynamicCodeGenerator.suggestNextCode("QAA", "1.1", "", Collections.emptyList()));
    }

    @Test
    void testValidateDisplayCodeFormat() {
        // Valid codes (including all suggested formats)
        assertNull(DynamicCodeGenerator.validateDisplayCode("H1.01.01.01"));
        assertNull(DynamicCodeGenerator.validateDisplayCode("Exhibit-1.1.1"));
        assertNull(DynamicCodeGenerator.validateDisplayCode("Appendix-1"));
        assertNull(DynamicCodeGenerator.validateDisplayCode("EV01"));
        assertNull(DynamicCodeGenerator.validateDisplayCode("MC_2026-01.A"));

        assertNull(DynamicCodeGenerator.validateDisplayCode(
            DynamicCodeGenerator.suggestNextCode("MOET", "1.1", "01.01", Collections.emptyList())));
        assertNull(DynamicCodeGenerator.validateDisplayCode(
            DynamicCodeGenerator.suggestNextCode("AUN_QA", "1.1", "01.01", Collections.emptyList())));
        assertNull(DynamicCodeGenerator.validateDisplayCode(
            DynamicCodeGenerator.suggestNextCode("ASIIN", "1.1", "01.01", Collections.emptyList())));
        assertNull(DynamicCodeGenerator.validateDisplayCode(
            DynamicCodeGenerator.suggestNextCode("QAA", "1.1", "01.01", Collections.emptyList())));

        // Empty / null
        assertNotNull(DynamicCodeGenerator.validateDisplayCode(null));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode(""));

        // Whitespace (leading, trailing, internal, tab, newline)
        assertNotNull(DynamicCodeGenerator.validateDisplayCode(" H1.01.01.01"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1.01.01.01 "));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("Exhibit 1.1.1"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1.01\t01"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1.01\n01"));

        // Length > 50
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("A".repeat(51)));

        // Consecutive dots, leading/trailing punctuation, invalid chars / diacritics
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1..01.01"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode(".H1.01.01"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1.01.01-"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("H1/01/01"));
        assertNotNull(DynamicCodeGenerator.validateDisplayCode("MinhChứng1"));
    }

    @Test
    void testVerifyDisplayCodeUniqueDocumentByHash(@TempDir Path tempDir) throws Exception {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );

        // Prepare target asset & temp files for legacy SHA-256 verification
        byte[] sameBytes = "same-document-content".getBytes(StandardCharsets.UTF_8);
        byte[] diffBytes = "different-document-content".getBytes(StandardCharsets.UTF_8);
        Path sameFile = tempDir.resolve("same.pdf");
        Path diffFile = tempDir.resolve("diff.pdf");
        Files.write(sameFile, sameBytes);
        Files.write(diffFile, diffBytes);
        String targetHash = sha256Hex(sameBytes);
        String otherHash = sha256Hex(diffBytes);

        // 1. Trailing space rejected with INVALID_FORMAT / 400
        JSONObject spaceRes = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.01 ", null);
        assertFalse(spaceRes.getBoolean("valid"));
        assertEquals("INVALID_FORMAT", spaceRes.getString("status"));
        assertEquals(400, spaceRes.getInt("http_status"));

        Map<String, Object> targetAsset = new HashMap<>();
        targetAsset.put("asset_uuid", "uuid-target");
        targetAsset.put("visibility_scope", "INSTITUTE_PUBLIC");
        targetAsset.put("owner_org_id", "ORG_CNTT");
        targetAsset.put("created_by", "100");
        targetAsset.put("current_file_id", 1L);
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_vault_assets"), eq("uuid-target")))
            .thenReturn(Collections.singletonList(targetAsset));

        Map<String, Object> targetFile = new HashMap<>();
        targetFile.put("sha256_hash", targetHash);
        targetFile.put("storage_path", "");
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_vault_files"), eq(1L), eq("uuid-target")))
            .thenReturn(Collections.singletonList(targetFile));

        when(mockEvidenceJdbc.queryForList(contains("FROM dbo.TBL_MINHCHUNG"), any(), any(), any()))
            .thenReturn(Collections.emptyList());

        // 2. Conflict with different Vault asset & different SHA-256 (confidential INTERNAL_TTKT title NOT leaked)
        Map<String, Object> secretConflict = new HashMap<>();
        secretConflict.put("link_id", 10L);
        secretConflict.put("asset_uuid", "uuid-secret");
        secretConflict.put("frame_id", 99);
        secretConflict.put("legacy_mc_id", 201);
        secretConflict.put("asset_code", "EV-2026-0099");
        secretConflict.put("title_vi", "TOP_SECRET_TITLE");
        secretConflict.put("visibility_scope", "INTERNAL_TTKT");
        secretConflict.put("owner_org_id", "ORG_TTKT");
        secretConflict.put("created_by", "200");
        secretConflict.put("sha256_hash", otherHash);
        secretConflict.put("storage_path", "");
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.01")))
            .thenReturn(Collections.singletonList(secretConflict));

        JSONObject conflictRes = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.01", null);
        assertFalse(conflictRes.getBoolean("valid"));
        assertEquals("CONFLICT_DIFFERENT_DOCUMENT", conflictRes.getString("status"));
        assertEquals(409, conflictRes.getInt("http_status"));
        assertFalse(conflictRes.getString("message").contains("TOP_SECRET_TITLE"), "Must not leak confidential asset title");

        // 3. Same asset on different frame -> SAME_DOCUMENT_REUSE
        Map<String, Object> sameAssetOtherFrame = new HashMap<>(secretConflict);
        sameAssetOtherFrame.put("asset_uuid", "uuid-target");
        sameAssetOtherFrame.put("frame_id", 99);
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.01")))
            .thenReturn(Collections.singletonList(sameAssetOtherFrame));
        JSONObject reuseSameAsset = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.01", null);
        assertTrue(reuseSameAsset.getBoolean("valid"));
        assertEquals("SAME_DOCUMENT_REUSE", reuseSameAsset.getString("status"));

        // 4. Different asset with identical SHA-256 on different frame -> SAME_DOCUMENT_REUSE
        Map<String, Object> sameHashOtherFrame = new HashMap<>(secretConflict);
        sameHashOtherFrame.put("asset_uuid", "uuid-dup");
        sameHashOtherFrame.put("sha256_hash", targetHash);
        sameHashOtherFrame.put("frame_id", 99);
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.01")))
            .thenReturn(Collections.singletonList(sameHashOtherFrame));
        JSONObject reuseSameHash = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.01", null);
        assertTrue(reuseSameHash.getBoolean("valid"));
        assertEquals("SAME_DOCUMENT_REUSE", reuseSameHash.getString("status"));

        // 5. Same frame_id even for same document -> DUPLICATE_IN_FRAME
        Map<String, Object> sameFrame = new HashMap<>(sameAssetOtherFrame);
        sameFrame.put("frame_id", 10);
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.01")))
            .thenReturn(Collections.singletonList(sameFrame));
        JSONObject dupInFrame = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.01", null);
        assertFalse(dupInFrame.getBoolean("valid"));
        assertEquals("DUPLICATE_IN_FRAME", dupInFrame.getString("status"));
        assertEquals(409, dupInFrame.getInt("http_status"));

        // 6. Legacy TBL_MINHCHUNG file hash check: different hash -> conflict, same hash -> reuse
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.02")))
            .thenReturn(Collections.emptyList());

        Map<String, Object> legacyDiff = new HashMap<>();
        legacyDiff.put("ID", 701);
        legacyDiff.put("f_id", 99);
        legacyDiff.put("ma_mc", "H1.01.01.02");
        legacyDiff.put("ten_mc", "Legacy Diff Doc");
        legacyDiff.put("path", diffFile.toAbsolutePath().toString());
        when(mockEvidenceJdbc.queryForList(contains("FROM dbo.TBL_MINHCHUNG"), eq(2038), eq("CTDT"), eq("H1.01.01.02")))
            .thenReturn(Collections.singletonList(legacyDiff));

        JSONObject legacyConflict = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.02", null);
        assertFalse(legacyConflict.getBoolean("valid"));
        assertEquals("CONFLICT_DIFFERENT_DOCUMENT", legacyConflict.getString("status"));
        assertEquals(409, legacyConflict.getInt("http_status"));

        Map<String, Object> legacySame = new HashMap<>(legacyDiff);
        legacySame.put("ID", 702);
        legacySame.put("path", sameFile.toAbsolutePath().toString());
        when(mockEvidenceJdbc.queryForList(contains("FROM dbo.TBL_MINHCHUNG"), eq(2038), eq("CTDT"), eq("H1.01.01.02")))
            .thenReturn(Collections.singletonList(legacySame));

        JSONObject legacyReuse = service.verifyDisplayCode(normalUser, "uuid-target", 2038, "CTDT", 10, "H1.01.01.02", null);
        assertTrue(legacyReuse.getBoolean("valid"));
        assertEquals("SAME_DOCUMENT_REUSE", legacyReuse.getString("status"));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Test
    void testGetVaultStatsSqlSafetyAndVisibilityBinding() {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);

        VaultCallerContext ttktCaller = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "TTKT", true
        );
        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );

        Map<String, Object> statsRow = new HashMap<>();
        statsRow.put("total_assets", 5);
        statsRow.put("public_count", 2);
        statsRow.put("dept_count", 2);
        statsRow.put("ttkt_count", 1);
        statsRow.put("en_ready_count", 3);

        List<String> capturedSql = new ArrayList<>();
        List<List<Object>> capturedParams = new ArrayList<>();

        doAnswer(inv -> {
            Object[] raw = inv.getArguments();
            capturedSql.add((String) raw[0]);
            List<Object> bound = new ArrayList<>();
            for (int i = 1; i < raw.length; i++) bound.add(raw[i]);
            capturedParams.add(bound);
            return statsRow;
        }).when(mockJdbc).queryForMap(anyString(), any(Object[].class));

        doAnswer(inv -> {
            Object[] raw = inv.getArguments();
            capturedSql.add((String) raw[0]);
            List<Object> bound = new ArrayList<>();
            for (int i = 2; i < raw.length; i++) bound.add(raw[i]);
            capturedParams.add(bound);
            return 4;
        }).when(mockJdbc).queryForObject(anyString(), eq(Integer.class), any(Object[].class));

        // 1. TTKT / Admin caller
        JSONObject adminStats = service.getVaultStats(ttktCaller);
        assertEquals(2, capturedSql.size());
        String adminAssetsSql = capturedSql.get(0);
        assertFalse(adminAssetsSql.contains("EXISTS ("), "Stats SQL must not contain EXISTS subquery inside aggregate (SQL Server Error 130)");
        assertFalse(adminAssetsSql.contains("SUM(CASE WHEN EXISTS"), "Stats SQL must not wrap EXISTS inside SUM()");
        assertTrue(adminAssetsSql.contains("SELECT DISTINCT ef.asset_uuid"), "Derived table must deduplicate asset_uuid to prevent row multiplication");
        assertEquals(5, adminStats.getInt("total_assets"));
        assertEquals(2, adminStats.getInt("public_count"));
        assertEquals(2, adminStats.getInt("dept_count"));
        assertEquals(1, adminStats.getInt("ttkt_count"));
        assertEquals(4, adminStats.getInt("total_links"));
        assertEquals(3, adminStats.getInt("en_ready_count"));
        assertTrue(capturedParams.get(0).isEmpty());
        assertTrue(capturedParams.get(1).isEmpty());

        // 2. Non-TTKT caller: strictly parameterized visibility filter & ttkt_count masked
        capturedSql.clear();
        capturedParams.clear();
        JSONObject userStats = service.getVaultStats(normalUser);
        assertEquals(2, capturedSql.size());
        for (String sql : capturedSql) {
            assertFalse(sql.contains("ORG_CNTT"), "orgId must be bound as parameter, never concatenated into SQL");
        }
        assertEquals(Arrays.asList("ORG_CNTT", "100", "gv@ptit.edu.vn"), capturedParams.get(0));
        assertEquals(Arrays.asList("ORG_CNTT", "100", "gv@ptit.edu.vn"), capturedParams.get(1));
        assertEquals(0, userStats.getInt("ttkt_count"));
        assertEquals(4, userStats.getInt("total_links"));
    }

    @Test
    void testLinkAssetToCycleGuards() {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );

        // Case A: Unauthorized INTERNAL_TTKT asset -> 403
        Map<String, Object> ttktAsset = new HashMap<>();
        ttktAsset.put("asset_uuid", "uuid-ttkt");
        ttktAsset.put("visibility_scope", "INTERNAL_TTKT");
        ttktAsset.put("owner_org_id", "ORG_TTKT");
        ttktAsset.put("created_by", "200");
        when(mockJdbc.queryForList(anyString(), eq("uuid-ttkt")))
            .thenReturn(Collections.singletonList(ttktAsset));

        EvidenceVaultService.VaultAccessException ex403 = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> service.linkAssetToCycle(normalUser, "uuid-ttkt", 2038, "CTDT", 10, "H1.01.01.01", null, null, null)
        );
        assertEquals(403, ex403.getStatusCode());

        // Case B: Duplicate display_code pointing to different document/hash within same cycle -> 409
        Map<String, Object> publicAsset = new HashMap<>();
        publicAsset.put("asset_uuid", "uuid-pub");
        publicAsset.put("visibility_scope", "INSTITUTE_PUBLIC");
        publicAsset.put("owner_org_id", "ORG_CNTT");
        publicAsset.put("created_by", "100");
        publicAsset.put("current_file_id", 1L);
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_vault_assets"), eq("uuid-pub")))
            .thenReturn(Collections.singletonList(publicAsset));

        Map<String, Object> targetFile = new HashMap<>();
        targetFile.put("sha256_hash", "aaa111");
        targetFile.put("storage_path", "");
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_vault_files"), eq(1L), eq("uuid-pub")))
            .thenReturn(Collections.singletonList(targetFile));

        Map<String, Object> conflictLink = new HashMap<>();
        conflictLink.put("link_id", 50L);
        conflictLink.put("asset_uuid", "uuid-other");
        conflictLink.put("frame_id", 99);
        conflictLink.put("legacy_mc_id", 300);
        conflictLink.put("asset_code", "EV-2026-0002");
        conflictLink.put("title_vi", "Other Doc");
        conflictLink.put("visibility_scope", "INSTITUTE_PUBLIC");
        conflictLink.put("owner_org_id", "ORG_CNTT");
        conflictLink.put("created_by", "100");
        conflictLink.put("sha256_hash", "bbb222");
        conflictLink.put("storage_path", "");
        when(mockJdbc.queryForList(contains("FROM dbo.evidence_cycle_links cl"), eq(2038), eq("CTDT"), eq("H1.01.01.01")))
            .thenReturn(Collections.singletonList(conflictLink));

        EvidenceVaultService.VaultAccessException ex409 = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> service.linkAssetToCycle(normalUser, "uuid-pub", 2038, "CTDT", 10, "H1.01.01.01", null, null, null)
        );
        assertEquals(409, ex409.getStatusCode());

        // Case C: Trailing space rejected directly by linkAssetToCycle -> 400
        EvidenceVaultService.VaultAccessException ex400 = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> service.linkAssetToCycle(normalUser, "uuid-pub", 2038, "CTDT", 10, "H1.01.01.01 ", null, null, null)
        );
        assertEquals(400, ex400.getStatusCode());
    }

    @Test
    void testUnlinkFromCyclePreservesVaultAsset() {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        VaultCallerContext ttktCaller = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "TTKT", true
        );

        Map<String, Object> linkRow = new HashMap<>();
        linkRow.put("link_id", 99L);
        linkRow.put("asset_uuid", "uuid-1");
        linkRow.put("legacy_mc_id", 555);
        linkRow.put("display_code", "H1.01.01.01");
        linkRow.put("kd_id", 2038);
        when(mockJdbc.queryForList(contains("evidence_cycle_links"), eq(99L)))
            .thenReturn(Collections.singletonList(linkRow));

        service.unlinkFromCycle(ttktCaller, 99L);

        verify(mockJdbc).update(contains("UPDATE dbo.evidence_cycle_links SET is_deleted = 1"), eq(99L));
        verify(mockEvidenceJdbc).update(contains("UPDATE dbo.TBL_MINHCHUNG SET IsDeleted = 1"), eq(555));
        boolean touchedVaultAsset = mockingDetails(mockJdbc).getInvocations().stream()
            .filter(inv -> "update".equals(inv.getMethod().getName()))
            .anyMatch(inv -> String.valueOf((Object) inv.getArgument(0)).contains("UPDATE dbo.evidence_vault_assets"));
        assertFalse(touchedVaultAsset, "Unlinking from a cycle must never delete or mutate the vault asset");
    }

    @Test
    void testSafeDeleteBlockedWhenUsageCountPositive() {
        EvidenceVaultService service = new EvidenceVaultService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);

        VaultCallerContext ttktCaller = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "TTKT", true
        );

        Map<String, Object> asset = new HashMap<>();
        asset.put("asset_uuid", "uuid-in-use");
        asset.put("visibility_scope", "INSTITUTE_PUBLIC");
        asset.put("owner_org_id", "ORG_TTKT");
        asset.put("created_by", "200");
        when(mockJdbc.queryForList(anyString(), eq("uuid-in-use")))
            .thenReturn(Collections.singletonList(asset));
        when(mockJdbc.queryForObject(contains("evidence_cycle_links"), eq(Integer.class), eq("uuid-in-use")))
            .thenReturn(2);

        EvidenceVaultService.VaultAccessException ex = assertThrows(
            EvidenceVaultService.VaultAccessException.class,
            () -> service.deleteAsset(ttktCaller, "uuid-in-use")
        );
        assertEquals(409, ex.getStatusCode());
    }
}
