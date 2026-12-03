package com.khcn.openalex;

import com.email.SendMailTLS;
import com.notification.NotificationExtend;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class ScimagoIngestionService {

    private static final Logger log = LoggerFactory.getLogger(ScimagoIngestionService.class);
    private static final String SCIMAGO_DOWNLOAD_URL = "https://www.scimagojr.com/journalrank.php";

    private final JdbcTemplate jdbcTemplate;

    @Autowired
    private NotificationExtend notificationExtend;

    public ScimagoIngestionService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

	/*@PostConstruct
	public void initDatabaseTables() {
	    try {
	        log.info("Initializing SCImago Database Tables...");
	        jdbcTemplate.execute(
	            "IF NOT EXISTS (SELECT * FROM sys.tables WHERE name = 'scimago_rankings') " +
	            "BEGIN " +
	            "CREATE TABLE scimago_rankings (" +
	            "    id INT IDENTITY(1,1) PRIMARY KEY," +
	            "    source_id INT NULL," +
	            "    title NVARCHAR(500) NOT NULL," +
	            "    issn_clean VARCHAR(8) NOT NULL," +
	            "    sjr_score FLOAT NULL," +
	            "    best_quartile VARCHAR(5) NOT NULL," +
	            "    h_index INT NULL," +
	            "    ranking_year INT NOT NULL," +
	            "    created_at DATETIME2 DEFAULT GETDATE()," +
	            "    CONSTRAINT UQ_issn_year UNIQUE (issn_clean, ranking_year)" +
	            "); " +
	            "CREATE INDEX IX_scimago_lookup ON scimago_rankings(issn_clean, ranking_year, best_quartile);" +
	            "END"
	        );
	        log.info("SCImago Database Tables initialized successfully.");
	    } catch (Exception e) {
	        log.error("Error initializing SCImago database tables: {}", e.getMessage(), e);
	    }
	}*/

    /**
     * Scheduled annual reminder on July 1st at 01:00 AM.
     * Checks whether SCImago rankings for the prior year have been uploaded;
     * if not, notifies ADMIN users (in-app + email) with step-by-step guidance.
     */
    @Scheduled(cron = "0 0 1 1 7 *")
    public void notifyAdminsIfScimagoUpdateNeeded() {
        int expectedYear = LocalDate.now().getYear() - 1;
        log.info("Checking SCImago dataset freshness for expected year {}...", expectedYear);

        try {
            Integer countForYear = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scimago_rankings WHERE ranking_year = ?",
                Integer.class, expectedYear
            );
            if (countForYear != null && countForYear > 0) {
                log.info("SCImago dataset for year {} is already present ({} records). No reminder needed.", expectedYear, countForYear);
                return;
            }

            // Avoid duplicate notifications within 30 days
            Integer recentAlerts = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE notification_code = 'SCIMAGO_UPDATE_DUE' AND entity_id = ? AND created_at > DATEADD(day, -30, GETDATE())",
                Integer.class, String.valueOf(expectedYear)
            );
            if (recentAlerts != null && recentAlerts > 0) {
                log.info("SCImago update reminder for year {} was already sent within the last 30 days.", expectedYear);
                return;
            }

            dispatchScimagoUpdateNotifications(expectedYear);
        } catch (Exception e) {
            log.error("Error while checking/notifying SCImago dataset update: {}", e.getMessage(), e);
        }
    }

    /**
     * Sends both in-app notification and email to ADMIN users with download/upload guidance.
     */
    public void dispatchScimagoUpdateNotifications(int expectedYear) {
        String title = "Cập nhật dữ liệu xếp hạng tạp chí SCImago năm " + expectedYear;
        String inAppMessage =
            "Dữ liệu xếp hạng tạp chí SCImago (SJR Q1-Q4) cho năm " + expectedYear + " chưa có trong hệ thống. " +
            "Hướng dẫn cập nhật: (1) Truy cập " + SCIMAGO_DOWNLOAD_URL + " và chọn năm " + expectedYear + "; " +
            "(2) Nhấn 'Download data' để tải tệp CSV (scimagojr " + expectedYear + ".csv); " +
            "(3) Vào trang Nhập liệu KPI -> chỉ số N3.08 (hoặc mục Cập nhật dữ liệu SCImago) để tải tệp CSV lên hệ thống.";

        // 1. In-app notification to ADMIN role
        try {
            notificationExtend.dispatchNotification(
                "SCIMAGO_UPDATE_DUE",
                "KHCN",
                "warning",
                title,
                inAppMessage,
                "ADMIN",
                null,
                "SCIMAGO",
                String.valueOf(expectedYear),
                "/kpi-input?code=N3.08",
                "SYSTEM",
                null
            );
            log.info("Dispatched in-app SCImago update notification for year {} to ADMIN users.", expectedYear);
        } catch (Exception e) {
            log.error("Failed to dispatch in-app SCImago notification: {}", e.getMessage(), e);
        }

        // 2. Email notification to ADMIN users
        try {
            List<String> adminEmails = jdbcTemplate.queryForList(
                "SELECT DISTINCT u.Email FROM users u " +
                "WHERE (UPPER(u.role_code) = 'ADMIN' OR u.Type = 1 OR u.Email = 'admin@ptit.edu.vn') " +
                "  AND u.Email IS NOT NULL AND u.Email <> '' " +
                "  AND (u.IsDeleted IS NULL OR u.IsDeleted = '0')",
                String.class
            );

            if (adminEmails == null || adminEmails.isEmpty()) {
                log.warn("No ADMIN email addresses found for SCImago update reminder.");
                return;
            }

            String emailHtml =
                "<div style='font-family: Arial, sans-serif; line-height: 1.6; color: #1e293b;'>" +
                "<h3 style='color: #0f172a;'>" + title + "</h3>" +
                "<p>Hệ thống QA-IMS chưa có dữ liệu xếp hạng tạp chí <strong>SCImago (SJR Q1–Q4)</strong> cho năm <strong>" + expectedYear + "</strong> (phục vụ tính chỉ số <strong>N3.08</strong>).</p>" +
                "<p><strong>Hướng dẫn cập nhật (khoảng 1 phút):</strong></p>" +
                "<ol>" +
                "<li>Truy cập trang chính thức của SCImago: <a href='" + SCIMAGO_DOWNLOAD_URL + "'>" + SCIMAGO_DOWNLOAD_URL + "</a></li>" +
                "<li>Chọn năm xếp hạng <strong>" + expectedYear + "</strong> (nếu chưa mặc định), sau đó nhấn nút <strong>\"Download data\"</strong> để tải tệp CSV (<code>scimagojr " + expectedYear + ".csv</code>).</li>" +
                "<li>Đăng nhập hệ thống QA-IMS bằng tài khoản <strong>ADMIN</strong>, mở mục <strong>Nhập liệu KPI → N3.08</strong> và tải tệp CSV vừa tải về vào khung <em>Cập nhật dữ liệu SCImago</em>.</li>" +
                "</ol>" +
                "<p style='font-size: 12px; color: #64748b;'>Lưu ý: Dữ liệu SCImago được cấp phép theo CC BY-NC-SA và chỉ cập nhật 1 lần/năm. Hệ thống sử dụng quy trình tải lên thủ công để tuân thủ điều khoản sử dụng của SCImago.</p>" +
                "</div>";

            SendMailTLS mailer = new SendMailTLS();
            for (String email : adminEmails) {
                try {
                    mailer.tlsmain(email.trim(), "[QA-IMS] " + title, emailHtml);
                    log.info("Sent SCImago update reminder email to {}", email.trim());
                } catch (Exception mailEx) {
                    log.warn("Failed to send SCImago reminder email to {}: {}", email, mailEx.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Error querying/sending ADMIN emails for SCImago reminder: {}", e.getMessage(), e);
        }
    }

    /**
     * Ingests an admin-uploaded SCImago CSV file into scimago_rankings.
     */
    public synchronized JSONObject ingestUploadedCsv(InputStream csvStream, String originalFilename, Integer targetYear) {
        JSONObject res = new JSONObject();
        int defaultYear = targetYear != null ? targetYear : (LocalDate.now().getYear() - 1);

        try {
            List<JournalRecord> records = parseAndNormalizeCsv(csvStream, defaultYear);
            if (records.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Không tìm thấy bản ghi tạp chí hợp lệ nào trong tệp CSV. Vui lòng kiểm tra lại đúng định dạng tệp tải từ scimagojr.com (phân tách bằng dấu ';', có cột Title, Issn, SJR Best Quartile).");
                return res;
            }

            int detectedYear = records.get(0).rankingYear();
            log.info("Extracted {} normalized journal-ISSN entries for year {} from uploaded file '{}'.",
                    records.size(), detectedYear, originalFilename);

            batchUpsertToSqlServer(records);

            String successMsg = "Cập nhật dữ liệu SCImago thành công: đã đồng bộ " + records.size() + " bản ghi tạp chí cho năm " + detectedYear + ".";
            log.info(successMsg);

            res.put("status", "SUCCESS");
            res.put("rankingYear", detectedYear);
            res.put("recordsSynced", records.size());
            res.put("message", successMsg);
            return res;
        } catch (Exception e) {
            log.error("Error occurred while processing uploaded SCImago CSV '{}'", originalFilename, e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xử lý tệp CSV SCImago: " + e.getMessage());
            return res;
        }
    }

    /**
     * Returns current SCImago dataset status and step-by-step update guidance.
     */
    public JSONObject getScimagoStatus() {
        JSONObject res = new JSONObject();
        int expectedYear = LocalDate.now().getYear() - 1;

        try {
            Map<String, Object> summary = jdbcTemplate.queryForMap(
                "SELECT MAX(ranking_year) AS latest_year, COUNT(*) AS total_records, MAX(created_at) AS last_updated FROM scimago_rankings"
            );
            Integer latestYear = summary.get("latest_year") != null ? ((Number) summary.get("latest_year")).intValue() : null;
            int totalRecords = summary.get("total_records") != null ? ((Number) summary.get("total_records")).intValue() : 0;
            Object lastUpdated = summary.get("last_updated");

            Integer latestYearRecords = 0;
            if (latestYear != null) {
                latestYearRecords = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM scimago_rankings WHERE ranking_year = ?",
                    Integer.class, latestYear
                );
            }

            boolean needsUpdate = (latestYear == null || latestYear < expectedYear);

            res.put("status", "SUCCESS");
            res.put("latestYear", latestYear != null ? latestYear : JSONObject.NULL);
            res.put("latestYearRecords", latestYearRecords != null ? latestYearRecords : 0);
            res.put("expectedYear", expectedYear);
            res.put("totalRecords", totalRecords);
            res.put("lastUpdated", lastUpdated != null ? lastUpdated.toString() : JSONObject.NULL);
            res.put("needsUpdate", needsUpdate);
            res.put("downloadUrl", SCIMAGO_DOWNLOAD_URL);
            res.put("attribution", "SCImago Journal & Country Rank (CC BY-NC-SA)");

            JSONArray steps = new JSONArray();
            steps.put("Truy cập trang chính thức SCImago Journal Rank: " + SCIMAGO_DOWNLOAD_URL);
            steps.put("Chọn năm xếp hạng cần cập nhật (mặc định năm " + expectedYear + ") và nhấn nút \"Download data\" để tải tệp CSV.");
            steps.put("Chọn tệp CSV vừa tải (scimagojr " + expectedYear + ".csv) và nhấn \"Tải lên & Cập nhật\" ngay bên dưới.");
            res.put("guidanceSteps", steps);
        } catch (Exception e) {
            log.error("Error fetching SCImago status: {}", e.getMessage(), e);
            res.put("status", "ERROR");
            res.put("message", e.getMessage());
        }
        return res;
    }

    private List<JournalRecord> parseAndNormalizeCsv(InputStream csvStream, int defaultYear) throws Exception {
        List<JournalRecord> recordList = new ArrayList<>();

        CSVFormat csvFormat = CSVFormat.DEFAULT.builder()
                .setDelimiter(';')
                .setQuote(null)
                .setHeader()
                .setSkipHeaderRecord(true)
                .setIgnoreHeaderCase(true)
                .setTrim(true)
                .build();

        try (Reader reader = new InputStreamReader(csvStream, StandardCharsets.UTF_8);
             CSVParser csvParser = new CSVParser(reader, csvFormat)) {

            Map<String, Integer> headerMap = csvParser.getHeaderMap();

            // Resolve exact column headers dynamically
            String titleHeader = findHeader(headerMap, "Title", "title");
            String issnHeader = findHeader(headerMap, "Issn", "issn", "ISSN");
            String quartileHeader = findHeader(headerMap, "SJR Best Quartile", "SJR Q", "SJR Quartile", "Sjr Q", "Quartile", "SJR_Quartile", "Best Quartile");
            String sourceIdHeader = findHeader(headerMap, "Sourceid", "SourceId", "source_id", "sourceid");
            String sjrHeader = findHeader(headerMap, "SJR", "sjr");
            String hIndexHeader = findHeader(headerMap, "H index", "h_index", "H-index", "hindex");

            // Smart year detection from headers (e.g. "Total Docs. (2025)")
            int detectedYear = defaultYear;
            if (headerMap != null) {
                for (String header : headerMap.keySet()) {
                    if (header.contains("Total Docs. (")) {
                        int start = header.indexOf("(") + 1;
                        int end = header.indexOf(")");
                        if (start > 0 && end > start) {
                            try {
                                detectedYear = Integer.parseInt(header.substring(start, end).trim());
                                log.info("Detected SCImago ranking year from CSV headers: {}", detectedYear);
                                break;
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }

            for (CSVRecord record : csvParser) {
                String title = getRecordVal(record, titleHeader);
                String rawIssnColumn = getRecordVal(record, issnHeader);
                String bestQuartile = getRecordVal(record, quartileHeader);

                if (title == null || title.isBlank()) {
                    continue;
                }
                
                if (rawIssnColumn == null || rawIssnColumn.isBlank() || "-".equals(rawIssnColumn)) {
                    continue;
                }

                if (bestQuartile == null || bestQuartile.isBlank() || "-".equals(bestQuartile)) {
                    bestQuartile = "-";
                }

                Integer sourceId = parseSafeInt(getRecordVal(record, sourceIdHeader));
                
                String rawSjr = getRecordVal(record, sjrHeader);
                Double sjrScore = rawSjr != null ? parseSafeDouble(rawSjr.replace(",", ".")) : null;
                
                Integer hIndex = parseSafeInt(getRecordVal(record, hIndexHeader));

                // Splitting multiple ISSNs separated by commas
                String[] rawIssns = rawIssnColumn.split(",");

                for (String rawIssn : rawIssns) {
                    // Normalization: Remove hyphens, spaces, uppercase
                    String cleanIssn = rawIssn.replaceAll("[^0-9X x]", "").trim().toUpperCase();

                    // Standard ISSN length must be 8 chars
                    if (cleanIssn.length() == 8) {
                        recordList.add(new JournalRecord(
                                sourceId,
                                title,
                                cleanIssn,
                                sjrScore,
                                bestQuartile,
                                hIndex,
                                detectedYear
                        ));
                    }
                }
            }
        }
        return recordList;
    }

    private String findHeader(Map<String, Integer> headerMap, String... candidates) {
        if (headerMap == null) return null;
        for (String cand : candidates) {
            for (String key : headerMap.keySet()) {
                if (key.equalsIgnoreCase(cand)) {
                    return key;
                }
            }
        }
        return candidates.length > 0 ? candidates[0] : null;
    }

    private String getRecordVal(CSVRecord record, String header) {
        if (header != null && record.isMapped(header)) {
            return record.get(header);
        }
        return null;
    }

    private void batchUpsertToSqlServer(List<JournalRecord> records) {
        String sql = """
            MERGE INTO scimago_rankings AS target
            USING (VALUES (?, ?, ?, ?, ?, ?, ?)) AS source (source_id, title, issn_clean, sjr_score, best_quartile, h_index, ranking_year)
            ON (target.issn_clean = source.issn_clean AND target.ranking_year = source.ranking_year)
            WHEN MATCHED THEN
                UPDATE SET 
                    target.title = source.title,
                    target.sjr_score = source.sjr_score,
                    target.best_quartile = source.best_quartile,
                    target.h_index = source.h_index
            WHEN NOT MATCHED THEN
                INSERT (source_id, title, issn_clean, sjr_score, best_quartile, h_index, ranking_year)
                VALUES (source.source_id, source.title, source.issn_clean, source.sjr_score, source.best_quartile, source.h_index, source.ranking_year);
            """;

        jdbcTemplate.batchUpdate(sql, records, 1000, (ps, r) -> {
            ps.setObject(1, r.sourceId());
            ps.setString(2, r.title());
            ps.setString(3, r.issnClean());
            ps.setObject(4, r.sjrScore());
            ps.setString(5, r.bestQuartile());
            ps.setObject(6, r.hIndex());
            ps.setInt(7, r.rankingYear());
        });
    }

    private Integer parseSafeInt(String val) {
        if (val == null) return null;
        try { return Integer.parseInt(val.trim()); } catch (Exception e) { return null; }
    }

    private Double parseSafeDouble(String val) {
        if (val == null) return null;
        try { return Double.parseDouble(val.trim()); } catch (Exception e) { return null; }
    }
}
