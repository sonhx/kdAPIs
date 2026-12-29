package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.Year;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified Generic Short-Form KPI API Controller (Phase 2 & 3).
 *
 * Serves Admin short-form inputs (`qa-dashboard` / `admin_short`) across all standard
 * RATIO, AVG_RATIO, SCORE (1-5), and COUNT KPIs through one clean, contract-driven API:
 *   GET    /kpi/short/registry
 *   GET    /kpi/short/{kpiCode}/template
 *   GET    /kpi/short/{kpiCode}/data?period=...
 *   POST   /kpi/short/{kpiCode}/save
 *   POST   /kpi/short/{kpiCode}/upload
 *   DELETE /kpi/short/{kpiCode}/data?period=...
 *
 * Safety guarantees:
 *  - Validates OOXML template signature (`profile=SHORT` & KPI code match) via KpiTemplateProfileHelper.
 *  - Enforces Policy 1A single-cycle validation via KpiPeriodValidationHelper.
 *  - Enforces non-destructive conflict protection (HTTP 409) & backup/restore via KpiSourcePrecedenceService.
 */
@RestController
@RequestMapping({"/api/kpi/short", "/kpi/short"})
public class KpiShortFormController {

    private static final Logger log = LoggerFactory.getLogger(KpiShortFormController.class);

    public enum ShortShape {
        RATIO,      // (numerator / denominator) * 100  (0 <= num <= den, den > 0)
        AVG_RATIO,  // numerator / denominator          (num >= 0, den > 0, e.g. G2.05)
        SCORE,      // average_score in [1.00, 5.00]
        COUNT       // total count >= 0
    }

    public static final class ShortKpiSpec {
        public final String kpiCode;
        public final String title;
        public final ShortShape shape;
        public final String cycleType; // term | quarterly | schoolyear | annual
        public final String templateFilename;
        public final String numeratorLabel;
        public final String denominatorLabel;
        public final String unit;
        public final List<String> numeratorKeywords;
        public final List<String> denominatorKeywords;
        public final boolean dualOrCombined;

        ShortKpiSpec(
                String kpiCode,
                String title,
                ShortShape shape,
                String cycleType,
                String templateFilename,
                String numeratorLabel,
                String denominatorLabel,
                String unit,
                List<String> numeratorKeywords,
                List<String> denominatorKeywords,
                boolean dualOrCombined) {
            this.kpiCode = kpiCode;
            this.title = title;
            this.shape = shape;
            this.cycleType = cycleType;
            this.templateFilename = templateFilename;
            this.numeratorLabel = numeratorLabel;
            this.denominatorLabel = denominatorLabel;
            this.unit = unit;
            this.numeratorKeywords = numeratorKeywords;
            this.denominatorKeywords = denominatorKeywords;
            this.dualOrCombined = dualOrCombined;
        }
    }

    private static final Map<String, ShortKpiSpec> SPECS = buildSpecs();

    private static Map<String, ShortKpiSpec> buildSpecs() {
        Map<String, ShortKpiSpec> m = new LinkedHashMap<>();

        // ── Dual-form & Combined KPIs (highest priority for clean short/long isolation) ──
        reg(m, "K6.03", "Tỷ lệ Khoa/ Bộ môn được đánh giá nội bộ", ShortShape.RATIO, "annual",
                "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx",
                "Số đơn vị được đánh giá", "Tổng số Khoa / Bộ môn", "%",
                List.of("duoc danh gia", "da danh gia"), List.of("tong so", "tong khoa", "tong don vi"), true);

        reg(m, "K6.04", "Số báo cáo tự đánh giá cấp cơ sở", ShortShape.COUNT, "annual",
                "mau_k604_bao_cao_tu_danh_gia_cap_co_so.xlsx",
                "Số báo cáo tự đánh giá hoàn thiện", null, "báo cáo",
                List.of("hoan thien", "bao cao tu danh gia"), List.of(), true);

        reg(m, "K6.05", "Tỷ lệ minh chứng QA được số hóa", ShortShape.RATIO, "annual",
                "mau_k605_minh_chung_qa_so_hoa.xlsx",
                "Số minh chứng đã số hóa", "Tổng số minh chứng QA", "%",
                List.of("da so hoa", "so hoa"), List.of("tong so", "tong ho so", "tong minh chung"), true);

        reg(m, "D8.05", "Tỷ lệ hệ thống dữ liệu có người chịu trách nhiệm", ShortShape.RATIO, "annual",
                "mau_d805_phan_quyen_he_thong_du_lieu.xlsx",
                "Số hệ thống có phân quyền", "Tổng số hệ thống dữ liệu", "%",
                List.of("phan quyen", "chiu trach nhiem"), List.of("tong so", "tong he thong"), true);

        reg(m, "D8.07", "Tỷ lệ hồ sơ QA được số hóa", ShortShape.RATIO, "schoolyear",
                "mau_d807_ho_so_qa_so_hoa.xlsx",
                "Số hồ sơ QA đã số hóa", "Tổng số hồ sơ QA", "%",
                List.of("da so hoa", "so hoa"), List.of("tong so", "tong ho so"), true);

        reg(m, "D8.08", "Tỷ lệ quy trình QA vận hành tự động", ShortShape.RATIO, "schoolyear",
                "mau_d808_quy_trinh_qa_tu_dong.xlsx",
                "Số quy trình QA tự động", "Tổng số quy trình QA", "%",
                List.of("tu dong"), List.of("tong so", "tong quy trinh"), true);

        reg(m, "C5.01", "Số CAPA được mở mỗi năm", ShortShape.COUNT, "schoolyear",
                "mau_c501_so_capa_mo.xlsx",
                "Tổng số CAPA được mở", null, "CAPA",
                List.of("capa mo", "capa duoc mo", "tong so capa"), List.of(), true);

        reg(m, "C5.02", "Tỷ lệ CAPA khép vòng đúng hạn", ShortShape.RATIO, "schoolyear",
                "mau_c502_capa_khep_vong_dung_han.xlsx",
                "Số CAPA hoàn thành đúng hạn", "Tổng số CAPA mở", "%",
                List.of("dung han", "khep vong"), List.of("tong so", "capa mo"), true);

        reg(m, "C5.03", "Tỷ lệ đề xuất cải tiến được phê duyệt", ShortShape.RATIO, "schoolyear",
                "mau_c503_de_xuat_cai_tien_phe_duyet.xlsx",
                "Số đề xuất được phê duyệt", "Tổng số đề xuất cải tiến", "%",
                List.of("phe duyet", "duoc duyet"), List.of("tong so", "tong de xuat"), true);

        reg(m, "C5.04", "Số báo cáo SAR được cập nhật đúng kỳ", ShortShape.COUNT, "annual",
                "mau_c504_bao_cao_sar_dung_ky.xlsx",
                "Số báo cáo SAR cập nhật đúng kỳ", null, "báo cáo",
                List.of("dung han", "dung ky"), List.of(), true);

        reg(m, "N3.01", "Số đề tài NCKH cấp Bộ/ HV được phê duyệt", ShortShape.COUNT, "schoolyear",
                "mau_n301_de_tai_nckh_phe_duyet.xlsx",
                "Số đề tài NCKH được phê duyệt", null, "đề tài",
                List.of("de tai", "phe duyet", "tong so"), List.of(), true);

        reg(m, "N3.07", "Số sáng chế, giải pháp hữu ích được cấp", ShortShape.COUNT, "annual",
                "mau_n307_sang_che_giai_phap_huu_ich.xlsx",
                "Số sáng chế, GPHI được cấp", null, "văn bằng",
                List.of("sang che", "duoc cap", "tong so"), List.of(), true);

        reg(m, "G2.02", "Tỷ lệ GV có chứng chỉ NVSP", ShortShape.RATIO, "schoolyear",
                "mau_g202_gv_chung_chi_nvsp.xlsx",
                "Số GV có chứng chỉ NVSP", "Tổng số GV", "%",
                List.of("nvsp", "nghiep vu su pham"), List.of("tong so gv", "tong gv", "tong so"), true);

        reg(m, "G2.07", "Tỷ lệ GV có chứng chỉ ngoại ngữ", ShortShape.RATIO, "schoolyear",
                "mau_g207_gv_chung_chi_ngoai_ngu.xlsx",
                "Số GV đạt chuẩn ngoại ngữ", "Tổng số GV", "%",
                List.of("ngoai ngu", "dat chuan nn"), List.of("tong so gv", "tong gv", "tong so"), true);

        reg(m, "H4.01", "Tỷ lệ SV sử dụng DV tư vấn học tập", ShortShape.RATIO, "term",
                "mau_h401_tu_van_hoc_tap.xlsx",
                "Số SV sử dụng DV tư vấn", "Tổng số SV", "%",
                List.of("tu van"), List.of("tong so sv", "tong sv", "tong so"), true);

        reg(m, "H4.06", "Tỷ lệ SV tham gia CLB học thuật - kỹ năng", ShortShape.RATIO, "term",
                "mau_h406_clb_hoc_thuat_ky_nang.xlsx",
                "Số SV tham gia CLB", "Tổng số SV", "%",
                List.of("clb", "cau lac bo"), List.of("tong so sv", "tong sv", "tong so"), true);

        reg(m, "N3.03", "Tỷ lệ công bố quốc tế", ShortShape.RATIO, "schoolyear",
                "mau_n303_cong_bo_quoc_te.xlsx",
                "Số bài báo công bố quốc tế", "Tổng số bài báo", "%",
                List.of("scopus", "wos", "quoc te"), List.of("tong so", "tong bai bao"), true);

        reg(m, "N3.08", "Tỷ lệ bài báo trên tạp chí uy tín (Q1-Q2)", ShortShape.RATIO, "schoolyear",
                "mau_n308_bai_bao_tap_chi_uy_tin.xlsx",
                "Số bài báo tạp chí uy tín", "Tổng số bài báo", "%",
                List.of("uy tin", "q1", "q2"), List.of("tong so", "tong bai bao"), true);

        reg(m, "N3.04", "Tỷ lệ doanh thu từ chuyển giao công nghệ", ShortShape.RATIO, "schoolyear",
                "mau_n304_doanh_thu_chuyen_giao.xlsx",
                "Doanh thu chuyển giao", "Tổng nguồn thu", "%",
                List.of("chuyen giao"), List.of("tong nguon thu", "tong doanh thu"), true);

        reg(m, "Q7.02", "Tỷ lệ chi cho đào tạo trên tổng nguồn thu", ShortShape.RATIO, "schoolyear",
                "mau_q702_chi_cho_dao_tao.xlsx",
                "Chi cho đào tạo", "Tổng nguồn thu", "%",
                List.of("chi cho dao tao", "chi dao tao"), List.of("tong nguon thu", "tong doanh thu"), true);

        reg(m, "Q7.03", "Tỷ lệ chi cho NCKH trên tổng nguồn thu", ShortShape.RATIO, "schoolyear",
                "mau_q703_chi_cho_nckh.xlsx",
                "Chi cho NCKH", "Tổng nguồn thu", "%",
                List.of("chi cho nckh", "chi nckh"), List.of("tong nguon thu", "tong doanh thu"), true);

        reg(m, "Q7.07", "Tỷ lệ thu hút nguồn thu ngoài ngân sách", ShortShape.RATIO, "schoolyear",
                "mau_q707_thu_ngoai_ngan_sach.xlsx",
                "Thu ngoài ngân sách", "Tổng nguồn thu", "%",
                List.of("ngoai ngan sach"), List.of("tong nguon thu", "tong doanh thu"), true);

        reg(m, "T1.06", "Tỷ lệ học phần được đánh giá CLO đầy đủ", ShortShape.RATIO, "term",
                "mau_t106_danh_gia_clo.xlsx",
                "Số học phần đánh giá CLO", "Tổng số học phần", "%",
                List.of("clo", "danh gia"), List.of("tong so", "tong hoc phan"), true);

        reg(m, "T1.07", "Mức độ hài lòng SV về CTĐT", ShortShape.SCORE, "term",
                "mau_t107_hai_long_sv_ctdt.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        // ── Standard single-variant RATIO / AVG_RATIO / SCORE KPIs ──
        reg(m, "T1.01", "Tỷ lệ sinh viên nhập học / Số lượng sinh viên trúng tuyển", ShortShape.RATIO, "schoolyear",
                "mau_t101_nhap_hoc_trung_tuyen.xlsx",
                "Số SV nhập học thực tế", "Số lượng sinh viên trúng tuyển", "%",
                List.of("nhap hoc", "thuc te"),
                List.of("trung tuyen", "so luong sinh vien trung tuyen"), false);

        reg(m, "T1.02", "Tỷ lệ duy trì sinh viên qua các năm học", ShortShape.RATIO, "schoolyear",
                "mau_t102_duy_tri_sv.xlsx",
                "Số SV tiếp tục học", "Tổng SV đầu năm", "%",
                List.of("tiep tuc", "duy tri"), List.of("tong", "dau nam", "ban dau"), false);

        reg(m, "T1.05", "Tỷ lệ SV thôi học, bảo lưu", ShortShape.RATIO, "schoolyear",
                "mau_t105_sv_thoi_hoc_bao_luu.xlsx",
                "Số SV thôi học, bảo lưu", "Tổng số SV ban đầu", "%",
                List.of("thoi hoc", "bao luu"), List.of("tong", "ban dau"), false);

        reg(m, "T1.08", "Tỷ lệ SV được cảnh báo học tập đúng hạn", ShortShape.RATIO, "term",
                "mau_t108_canh_bao_hoc_tap.xlsx",
                "Số SV cảnh báo đúng hạn", "Tổng số SV thuộc diện cảnh báo", "%",
                List.of("dung han"), List.of("tong", "canh bao"), false);

        reg(m, "T1.09", "Tỷ lệ SV tham gia NCKH", ShortShape.RATIO, "schoolyear",
                "mau_t109_sv_tham_gia_nckh.xlsx",
                "Số SV tham gia NCKH", "Tổng số SV", "%",
                List.of("tham gia nckh", "sv nckh", "nckh", "cong trinh"), List.of("tong so sv", "tong sv"), false);

        reg(m, "T1.10", "Tỷ lệ SV đạt giải thưởng học thuật", ShortShape.RATIO, "schoolyear",
                "mau_t110_sv_dat_giai_hoc_thuat.xlsx",
                "Số SV đạt giải thưởng", "Tổng số SV", "%",
                List.of("dat giai"), List.of("tong so sv", "tong sv"), false);

        reg(m, "G2.01", "Tỷ lệ GV có trình độ tiến sĩ", ShortShape.RATIO, "schoolyear",
                "mau_g201_gv_trinh_do_tien_si.xlsx",
                "Số GV trình độ tiến sĩ", "Tổng số GV cơ hữu", "%",
                List.of("tien si"), List.of("tong so gv", "co huu"), false);

        reg(m, "G2.03", "Tỷ lệ GV được tập huấn QA/ OBE", ShortShape.RATIO, "schoolyear",
                "mau_g203_tap_huan_qa_obe_gv.xlsx",
                "Số GV được tập huấn QA/OBE", "Tổng số GV", "%",
                List.of("tap huan"), List.of("tong so gv", "tong gv"), false);

        reg(m, "G2.04", "Tỷ lệ GV hướng dẫn ĐATN", ShortShape.RATIO, "schoolyear",
                "mau_g204_gv_huong_dan_datn.xlsx",
                "Số GV hướng dẫn ĐATN", "Tổng GV cơ hữu", "%",
                List.of("huong dan", "datn"), List.of("tong gv", "tong so gv", "co huu"), true);

        reg(m, "G2.05", "Số bài báo bình quân mỗi GV", ShortShape.AVG_RATIO, "schoolyear",
                "mau_g205_bai_bao_binh_quan_gv.xlsx",
                "Tổng số bài báo", "Tổng số GV cơ hữu", "bài/GV",
                List.of("bai bao"), List.of("tong so gv", "gv co huu"), false);

        reg(m, "G2.06", "Tỷ lệ GV tham gia hội thảo quốc tế", ShortShape.RATIO, "schoolyear",
                "mau_g206_gv_tham_gia_hoi_thao_quoc_te.xlsx",
                "Số GV tham gia hội thảo quốc tế", "Tổng số GV", "%",
                List.of("hoi thao"), List.of("tong so gv", "tong gv"), false);

        reg(m, "G2.08", "Tỷ lệ GV có chứng chỉ chuyển đổi số", ShortShape.RATIO, "schoolyear",
                "mau_g208_gv_chung_chi_chuyen_doi_so.xlsx",
                "Số GV có chứng chỉ CĐS", "Tổng số GV", "%",
                List.of("chuyen doi so", "cds"), List.of("tong so gv", "tong gv"), false);

        reg(m, "G2.09", "Mức độ hài lòng GV về điều kiện làm việc", ShortShape.SCORE, "term",
                "mau_g209_hai_long_gv_dieu_kien_lam_viec.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "N3.02", "Tỷ lệ đề tài hoàn thành đúng hạn", ShortShape.RATIO, "schoolyear",
                "mau_n302_de_tai_hoan_thanh_dung_han.xlsx",
                "Số đề tài hoàn thành đúng hạn", "Tổng số đề tài đến hạn", "%",
                List.of("dung han", "hoan thanh"), List.of("tong so", "tong de tai"), false);

        reg(m, "N3.05", "Tỷ lệ SV tham gia nghiên cứu với GV", ShortShape.RATIO, "schoolyear",
                "mau_n305_sv_tham_gia_nckh_voi_gv.xlsx",
                "Số SV NCKH với GV", "Tổng số SV", "%",
                List.of("nckh", "nghien cuu", "de tai voi gv", "tham gia de tai"), List.of("tong so sv", "tong sv"), false);

        reg(m, "N3.06", "Tỷ lệ GV có công trình được trích dẫn", ShortShape.RATIO, "schoolyear",
                "mau_n306_gv_co_cong_trinh_trich_dan.xlsx",
                "Số GV có công trình trích dẫn", "Tổng số GV cơ hữu", "%",
                List.of("trich dan"), List.of("tong so gv", "gv co huu"), false);

        reg(m, "H4.02", "Mức độ hài lòng SV về tư vấn việc làm", ShortShape.SCORE, "term",
                "mau_h402_hai_long_sv_tu_van_viec_lam.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "H4.03", "Mức độ hài lòng SV về hoạt động ngoại khóa", ShortShape.SCORE, "term",
                "mau_h403_hai_long_sv_hoat_dong_ngoai_khoa.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "H4.04", "Mức độ hài lòng về thư viện và học liệu số", ShortShape.SCORE, "term",
                "mau_h404_hai_long_thu_vien_hoc_lieu_so.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "H4.05", "Mức độ hài lòng về phòng máy, thí nghiệm", ShortShape.SCORE, "term",
                "mau_h405_hai_long_phong_may_thi_nghiem.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "H4.07", "Tỷ lệ SV tham gia hoạt động cộng đồng", ShortShape.RATIO, "schoolyear",
                "mau_h407_hoat_dong_cong_dong_sv.xlsx",
                "Số SV tham gia hoạt động cộng đồng", "Tổng số SV", "%",
                List.of("cong dong"), List.of("tong so sv", "tong sv"), false);

        reg(m, "H4.08", "Tỷ lệ SV có việc làm sau 12 tháng tốt nghiệp", ShortShape.RATIO, "annual",
                "mau_h408_khao_sat_viec_lam_cuu_sv.xlsx",
                "Số SV có việc làm trong 12 tháng", "Tổng SV khảo sát", "%",
                List.of("co viec lam", "viec lam trong 12", "viec lam"),
                List.of("tong sv khao sat", "tong so sv", "tong sv"), false);

        reg(m, "C5.05", "Mức độ hài lòng về phản hồi cải tiến", ShortShape.SCORE, "term",
                "mau_c505_hai_long_phan_hoi_cai_tien.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "Q7.04", "Mức độ hài lòng cán bộ về môi trường làm việc", ShortShape.SCORE, "term",
                "mau_q704_hai_long_can_bo_moi_truong_lam_viec.xlsx",
                "Điểm trung bình hài lòng (1–5)", null, "điểm",
                List.of("diem trung binh", "diem tb", "hai long"), List.of(), false);

        reg(m, "Q7.05", "Tỷ lệ GV đạt chuẩn khối lượng giảng dạy", ShortShape.RATIO, "schoolyear",
                "mau_q705_gv_dat_chuan_khoi_luong_giang_day.xlsx",
                "Số GV đạt chuẩn khối lượng", "Tổng số GV", "%",
                List.of("dat chuan"), List.of("tong so gv", "tong gv"), false);

        reg(m, "Q7.06", "Tỷ lệ nhân viên hoàn thành nhiệm vụ", ShortShape.RATIO, "schoolyear",
                "mau_q706_nhan_vien_hoan_thanh_nhiem_vu.xlsx",
                "Số nhân viên hoàn thành nhiệm vụ", "Tổng số nhân viên", "%",
                List.of("hoan thanh"), List.of("tong so", "tong nhan vien"), false);

        reg(m, "D8.01", "Tỷ lệ học phần được quản lý trên LMS", ShortShape.RATIO, "term",
                "mau_d801_hoc_phan_lms.xlsx",
                "Số học phần quản lý trên LMS", "Tổng số học phần", "%",
                List.of("lms"), List.of("tong so", "tong hoc phan"), false);

        reg(m, "D8.02", "Tỷ lệ GV sử dụng LMS thường xuyên", ShortShape.RATIO, "term",
                "mau_d802_gv_su_dung_lms.xlsx",
                "Số GV sử dụng LMS thường xuyên", "Tổng số GV", "%",
                List.of("su dung lms", "lms", "truy cap"), List.of("tong so gv", "tong gv"), false);

        reg(m, "D8.03", "Tỷ lệ SV truy cập LMS trung bình mỗi tuần", ShortShape.RATIO, "term",
                "mau_d803_sv_truy_cap_lms.xlsx",
                "Số SV truy cập LMS", "Tổng số SV", "%",
                List.of("truy cap lms", "lms", "truy cap"), List.of("tong so sv", "tong sv"), false);

        reg(m, "D8.04", "Tỷ lệ dữ liệu cập nhật trên Dashboard QA", ShortShape.RATIO, "quarterly",
                "mau_d804_du_lieu_dashboard_qa.xlsx",
                "Số KPI được cập nhật", "Tổng số KPI", "%",
                List.of("cap nhat"), List.of("tong so", "tong kpi"), false);

        return Collections.unmodifiableMap(m);
    }

    private static void reg(
            Map<String, ShortKpiSpec> map,
            String code,
            String title,
            ShortShape shape,
            String cycleType,
            String templateFilename,
            String numLabel,
            String denLabel,
            String unit,
            List<String> numKw,
            List<String> denKw,
            boolean dualOrCombined) {
        map.put(code.toUpperCase(Locale.ROOT), new ShortKpiSpec(
                code.toUpperCase(Locale.ROOT), title, shape, cycleType, templateFilename,
                numLabel, denLabel, unit, numKw, denKw, dualOrCombined
        ));
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private KpiSourcePrecedenceService sourcePrecedenceService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    private KpiBatchLedgerService ledger() {
        return batchLedgerService != null ? batchLedgerService : new KpiBatchLedgerService(jdbcTemplate);
    }

    @PostConstruct
    public void ensureShortFormTableExists() {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.execute(
                    "IF NOT EXISTS (SELECT 1 FROM sys.objects WHERE object_id = OBJECT_ID(N'dbo.kpi_short_form_entries') AND type = N'U') "
                            + "BEGIN "
                            + "CREATE TABLE dbo.kpi_short_form_entries ("
                            + "  id BIGINT IDENTITY(1,1) NOT NULL PRIMARY KEY, "
                            + "  kpi_code NVARCHAR(20) NOT NULL, "
                            + "  period_code NVARCHAR(60) NOT NULL, "
                            + "  report_period_label NVARCHAR(80) NULL, "
                            + "  short_shape NVARCHAR(20) NOT NULL, "
                            + "  numerator DECIMAL(18,4) NULL, "
                            + "  denominator DECIMAL(18,4) NULL, "
                            + "  score_value DECIMAL(8,2) NULL, "
                            + "  computed_value DECIMAL(18,4) NOT NULL, "
                            + "  source_mode NVARCHAR(30) NOT NULL DEFAULT N'MANUAL_DIRECT', "
                            + "  file_name NVARCHAR(255) NULL, "
                            + "  notes NVARCHAR(1000) NULL, "
                            + "  updated_by INT NULL, "
                            + "  updated_at DATETIME2 NOT NULL DEFAULT SYSDATETIME(), "
                            + "  CONSTRAINT UQ_kpi_short_form_entries_kpi_period UNIQUE (kpi_code, period_code)"
                            + "); "
                            + "END"
            );
        } catch (Exception e) {
            log.debug("ensureShortFormTableExists notice: {}", e.getMessage());
        }
    }

    public static ShortKpiSpec resolveSpec(String rawCode) {
        if (rawCode == null) return null;
        String clean = rawCode.trim().toUpperCase(Locale.ROOT);
        if (SPECS.containsKey(clean)) return SPECS.get(clean);
        // Allow compact codes like "K603" -> "K6.03"
        Matcher m = Pattern.compile("^([A-Z]\\d)(\\d{2})$").matcher(clean);
        if (m.matches()) {
            return SPECS.get(m.group(1) + "." + m.group(2));
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // 0. GET /kpi/short/registry
    // -------------------------------------------------------------------------
    @GetMapping(value = "/registry", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getRegistry() {
        JSONObject res = new JSONObject();
        JSONArray items = new JSONArray();
        for (ShortKpiSpec s : SPECS.values()) {
            KpiBatchPolicyRegistry.AccumulationPolicy policy =
                    KpiBatchPolicyRegistry.getPolicy(s.kpiCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT);
            JSONObject item = new JSONObject();
            item.put("kpi_code", s.kpiCode);
            item.put("title", s.title);
            item.put("shape", s.shape.name());
            item.put("cycle_type", s.cycleType);
            item.put("template_filename", s.templateFilename);
            item.put("numerator_label", s.numeratorLabel);
            item.put("denominator_label", s.denominatorLabel != null ? s.denominatorLabel : JSONObject.NULL);
            item.put("unit", s.unit);
            item.put("dual_or_combined", s.dualOrCombined);
            item.put("accumulation_policy", policy.name());
            item.put("accumulation_policy_label", KpiBatchPolicyRegistry.getPolicyLabelVi(policy));
            item.put("append_allowed", KpiBatchPolicyRegistry.isAppendAllowed(
                    s.kpiCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT, false));
            items.put(item);
        }
        res.put("status", "SUCCESS");
        res.put("count", items.length());
        res.put("kpis", items);
        return jsonOk(res);
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/short/{kpiCode}/template
    // -------------------------------------------------------------------------
    @GetMapping("/{kpiCode}/template")
    public ResponseEntity<byte[]> downloadShortTemplate(@PathVariable("kpiCode") String kpiCode) {
        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return ResponseEntity.notFound().build();
        }
        byte[] bytes = KpiTemplateProfileHelper.loadCanonicalTemplate(
                spec.templateFilename,
                KpiTemplateProfileHelper.PROFILE_SHORT,
                spec.templateFilename
        );
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        bytes = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                bytes,
                KpiTemplateProfileHelper.PROFILE_SHORT,
                spec.kpiCode,
                spec.templateFilename
        );
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + spec.templateFilename + "\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
    }

    // -------------------------------------------------------------------------
    // 2. GET /kpi/short/{kpiCode}/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/{kpiCode}/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getShortData(
            @PathVariable("kpiCode") String kpiCode,
            @RequestParam(value = "period", required = false) String periodParam) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }

        PeriodInfo targetPeriod = normalizePeriod(periodParam, spec.cycleType);
        JSONObject payload = buildDataResponse(spec, targetPeriod.periodCode);
        payload.put("status", "SUCCESS");
        return jsonOk(payload);
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/short/{kpiCode}/save
    // -------------------------------------------------------------------------
    @PostMapping(value = "/{kpiCode}/save", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveShortManual(
            @PathVariable("kpiCode") String kpiCode,
            @RequestBody Map<String, Object> body) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }

        String periodRaw = body != null && body.get("period") != null ? String.valueOf(body.get("period")).trim() : null;
        PeriodInfo periodInfo = normalizePeriod(periodRaw, spec.cycleType);
        boolean confirmOverride = parseBoolean(body != null ? body.get("confirm_override") : null);
        boolean dryRun = parseBoolean(body != null ? body.get("dry_run") : null);
        boolean confirmWarnings = parseBoolean(body != null ? body.get("confirm_warnings") : null);
        boolean sharedDenominator = parseBoolean(body != null ? body.get("shared_denominator") : null);
        Integer sampleSize = parseIntObj(body != null ? body.get("sample_size") : null);
        Integer actorId = parseIntObj(body != null ? (body.get("uploaded_by") != null ? body.get("uploaded_by") : body.get("user_id")) : null);
        String actorName = body != null && body.get("uploaded_by_name") != null ? String.valueOf(body.get("uploaded_by_name")).trim() : null;
        String batchLabel = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")).trim() : null;
        String sourceOrgId = body != null && body.get("source_org_id") != null ? String.valueOf(body.get("source_org_id")).trim() : null;
        String sourceOrgName = body != null && body.get("source_org_name") != null ? String.valueOf(body.get("source_org_name")).trim() : null;
        String uploadModeRaw = body != null && body.get("upload_mode") != null ? String.valueOf(body.get("upload_mode")).trim() : null;
        String targetBatchId = body != null && body.get("target_batch_id") != null ? String.valueOf(body.get("target_batch_id")).trim() : null;
        String userNotes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";

        ParsedValues parsed = extractValuesFromPayload(spec, body);
        if (parsed.error != null) {
            return jsonError(HttpStatus.BAD_REQUEST, parsed.error);
        }

        KpiBatchLedgerService.IncomingBatch incoming = buildIncomingBatch(
                spec, periodInfo, parsed, sampleSize, sharedDenominator,
                "MANUAL_DIRECT", batchLabel, sourceOrgId, sourceOrgName,
                null, null, userNotes, actorId, actorName
        );

        return processBatchSubmission(
                spec, periodInfo, incoming,
                KpiBatchLedgerService.UploadMode.parse(uploadModeRaw),
                targetBatchId, dryRun, confirmWarnings, confirmOverride,
                "ADMIN_SHORT_MANUAL", "Nhập trực tiếp"
        );
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/short/{kpiCode}/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/{kpiCode}/upload", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadShortExcel(
            @PathVariable("kpiCode") String kpiCode,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String periodParam,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "user_id", required = false) Integer userId,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "sample_size", required = false) Integer sampleSizeParam,
            @RequestParam(value = "shared_denominator", defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", defaultValue = "false") boolean confirmWarnings,
            @RequestParam(value = "confirm_override", defaultValue = "false") boolean confirmOverride) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }
        if (file == null || file.isEmpty()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
        }

        try {
            byte[] bytes = file.getBytes();

            // 1. Validate OOXML template profile & KPI signature
            String profileError = KpiTemplateProfileHelper.validateUploadedTemplate(
                    bytes,
                    spec.kpiCode,
                    KpiTemplateProfileHelper.PROFILE_SHORT,
                    spec.dualOrCombined
            );
            if (profileError != null) {
                return jsonError(HttpStatus.BAD_REQUEST, profileError);
            }

            // 2. Parse short-form Excel workbook
            ExcelParseResult excel = parseShortWorkbook(bytes, spec, periodParam);
            if (excel.error != null) {
                return jsonError(HttpStatus.BAD_REQUEST, excel.error);
            }

            // 3. Enforce Policy 1A (single cycle matching selected KPI card period)
            String cycleError = KpiPeriodValidationHelper.validateSingleCycle(periodParam, excel.discoveredPeriods);
            if (cycleError != null) {
                return jsonError(HttpStatus.BAD_REQUEST, cycleError);
            }

            PeriodInfo targetPeriod = excel.periodInfo;
            Integer actorId = uploadedBy != null ? uploadedBy : userId;
            Integer effectiveSampleSize = sampleSizeParam != null ? sampleSizeParam : excel.sampleSize;
            String sha256 = KpiBatchLedgerService.computeSha256(bytes);

            KpiBatchLedgerService.IncomingBatch incoming = buildIncomingBatch(
                    spec, targetPeriod, excel.values, effectiveSampleSize, sharedDenominator,
                    "EXCEL_UPLOAD", batchLabel, sourceOrgId, sourceOrgName,
                    file.getOriginalFilename(), sha256, excel.notes, actorId, uploadedByName
            );

            return processBatchSubmission(
                    spec, targetPeriod, incoming,
                    KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                    targetBatchId, dryRun, confirmWarnings, confirmOverride,
                    "ADMIN_SHORT_EXCEL", "Tải lên Excel"
            );
        } catch (Exception e) {
            log.error("Error uploading short-form Excel for {}: {}", spec.kpiCode, e.getMessage(), e);
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "Không thể đọc tệp Excel: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/short/{kpiCode}/data (Soft-delete all active batches in period)
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/{kpiCode}/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteShortData(
            @PathVariable("kpiCode") String kpiCode,
            @RequestParam("period") String periodParam,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }

        PeriodInfo targetPeriod = normalizePeriod(periodParam, spec.cycleType);
        KpiBatchLedgerService svc = ledger();
        if (svc.isPeriodApproved(spec.kpiCode, targetPeriod.periodCode)) {
            return jsonPeriodApprovedError(spec.kpiCode, targetPeriod.periodCode);
        }

        ensureLegacySeededIfNeeded(spec, targetPeriod.periodCode);
        KpiBatchLedgerService.MutationOutcome delOutcome = svc.deleteAllBatches(
                spec.kpiCode,
                targetPeriod.periodCode,
                KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                spec.shape,
                actorId,
                actorName,
                "Xóa toàn bộ các đợt dữ liệu trong kỳ"
        );

        jdbcTemplate.update(
                "DELETE FROM dbo.kpi_short_form_entries WHERE kpi_code = ? AND period_code = ?",
                spec.kpiCode, targetPeriod.periodCode
        );

        KpiSourcePrecedenceService.SyncOutcome revert = sourcePrecedenceService.revertShortFormOverride(
                spec.kpiCode,
                targetPeriod.periodCode,
                actorId
        );

        JSONObject payload = buildDataResponse(spec, targetPeriod.periodCode);
        payload.put("status", "SUCCESS");
        payload.put("operation_id", delOutcome.operationId != null ? delOutcome.operationId : JSONObject.NULL);
        payload.put("restored_dept_long", revert.restoredDeptLong);
        payload.put("restored_value", revert.restoredValue != null ? revert.restoredValue : JSONObject.NULL);
        payload.put("active_input_profile", revert.activeProfile);
        payload.put("message", revert.restoredDeptLong
                ? "Đã xóa bản ghi ghi đè của Quản trị viên và khôi phục dữ liệu của đơn vị (" + formatNum(revert.restoredValue) + ")."
                : "Đã xóa dữ liệu cho " + spec.kpiCode + " (" + targetPeriod.label + "). Có thể khôi phục từ Lịch sử đợt tải lên.");
        return jsonOk(payload);
    }

    // -------------------------------------------------------------------------
    // 6. DELETE /kpi/short/{kpiCode}/batches/{batchId} (Delete single batch & recompute)
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/{kpiCode}/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatch(
            @PathVariable("kpiCode") String kpiCode,
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String periodParam,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }

        PeriodInfo targetPeriod = normalizePeriod(periodParam, spec.cycleType);
        KpiBatchLedgerService svc = ledger();
        if (svc.isPeriodApproved(spec.kpiCode, targetPeriod.periodCode)) {
            return jsonPeriodApprovedError(spec.kpiCode, targetPeriod.periodCode);
        }

        ensureLegacySeededIfNeeded(spec, targetPeriod.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = svc.deleteBatch(
                spec.kpiCode,
                targetPeriod.periodCode,
                KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                spec.shape,
                batchId,
                actorId,
                actorName,
                null
        );

        if (outcome.error != null) {
            return jsonError(HttpStatus.NOT_FOUND, outcome.error);
        }

        JSONObject payload;
        if (outcome.activeBatches.isEmpty()) {
            jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_short_form_entries WHERE kpi_code = ? AND period_code = ?",
                    spec.kpiCode, targetPeriod.periodCode
            );
            KpiSourcePrecedenceService.SyncOutcome revert = sourcePrecedenceService.revertShortFormOverride(
                    spec.kpiCode, targetPeriod.periodCode, actorId
            );
            payload = buildDataResponse(spec, targetPeriod.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("operation_id", outcome.operationId);
            payload.put("restored_dept_long", revert.restoredDeptLong);
            payload.put("restored_value", revert.restoredValue != null ? revert.restoredValue : JSONObject.NULL);
            payload.put("active_value", revert.restoredDeptLong && revert.restoredValue != null ? revert.restoredValue : JSONObject.NULL);
            payload.put("message", revert.restoredDeptLong
                    ? "Đã xóa đợt cuối cùng và khôi phục dữ liệu của đơn vị (" + formatNum(revert.restoredValue) + ")."
                    : "Đã xóa đợt cuối cùng của kỳ " + targetPeriod.label + ".");
        } else {
            String note = materializeAggregateToSummaryAndKpi(spec, targetPeriod, outcome.aggregate, outcome.activeBatches, actorId);
            payload = buildDataResponse(spec, targetPeriod.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("operation_id", outcome.operationId);
            payload.put("active_value", outcome.aggregate.computedValue);
            payload.put("calc_note", note);
            payload.put("message", "Đã xóa đợt dữ liệu và tự động tính lại tổng hợp từ "
                    + outcome.activeBatches.size() + " đợt còn lại (" + formatNum(outcome.aggregate.computedValue) + ").");
        }
        return jsonOk(payload);
    }

    // -------------------------------------------------------------------------
    // 7. PATCH /kpi/short/{kpiCode}/batches/{batchId} (Rename batch label / notes)
    // -------------------------------------------------------------------------
    @PatchMapping(value = "/{kpiCode}/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> updateBatchLabel(
            @PathVariable("kpiCode") String kpiCode,
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }
        String periodRaw = body != null && body.get("period") != null ? String.valueOf(body.get("period")).trim() : null;
        PeriodInfo targetPeriod = normalizePeriod(periodRaw, spec.cycleType);
        String newLabel = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")).trim() : null;
        String newNotes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : null;

        boolean ok = ledger().updateBatchMetadata(
                spec.kpiCode, targetPeriod.periodCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                batchId, newLabel, newNotes
        );
        if (!ok) {
            return jsonError(HttpStatus.NOT_FOUND, "Không tìm thấy đợt dữ liệu để cập nhật.");
        }
        JSONObject payload = buildDataResponse(spec, targetPeriod.periodCode);
        payload.put("status", "SUCCESS");
        payload.put("message", "Đã cập nhật thông tin đợt dữ liệu.");
        return jsonOk(payload);
    }

    // -------------------------------------------------------------------------
    // 8. POST /kpi/short/{kpiCode}/batches/restore (Atomic Undo / Restore)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/{kpiCode}/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatch(
            @PathVariable("kpiCode") String kpiCode,
            @RequestBody Map<String, Object> body) {

        ShortKpiSpec spec = resolveSpec(kpiCode);
        if (spec == null) {
            return jsonError(HttpStatus.NOT_FOUND, "Chỉ số KPI '" + kpiCode + "' chưa hỗ trợ nhập liệu trên biểu mẫu này.");
        }

        String periodRaw = body != null && body.get("period") != null ? String.valueOf(body.get("period")).trim() : null;
        PeriodInfo targetPeriod = normalizePeriod(periodRaw, spec.cycleType);
        KpiBatchLedgerService svc = ledger();
        if (svc.isPeriodApproved(spec.kpiCode, targetPeriod.periodCode)) {
            return jsonPeriodApprovedError(spec.kpiCode, targetPeriod.periodCode);
        }

        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")).trim() : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")).trim() : null;
        Integer actorId = parseIntObj(body != null ? (body.get("actor_id") != null ? body.get("actor_id") : body.get("user_id")) : null);
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")).trim() : null;

        KpiBatchLedgerService.MutationOutcome outcome = svc.restoreBatchOrOperation(
                spec.kpiCode, targetPeriod.periodCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                spec.shape, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return jsonError(HttpStatus.BAD_REQUEST, outcome.error);
        }

        String note = materializeAggregateToSummaryAndKpi(spec, targetPeriod, outcome.aggregate, outcome.activeBatches, actorId);
        JSONObject payload = buildDataResponse(spec, targetPeriod.periodCode);
        payload.put("status", "SUCCESS");
        payload.put("operation_id", outcome.operationId);
        payload.put("active_value", outcome.aggregate.computedValue);
        payload.put("calc_note", note);
        payload.put("message", "Đã khôi phục thành công dữ liệu từ lịch sử (" + outcome.activeBatches.size()
                + " đợt đang hoạt động, giá trị: " + formatNum(outcome.aggregate.computedValue) + ").");
        return jsonOk(payload);
    }

    // -------------------------------------------------------------------------
    // Shared Multi-Batch Submission Pipeline (Dry-Run + Guardrails + Commit)
    // -------------------------------------------------------------------------
    private KpiBatchLedgerService.IncomingBatch buildIncomingBatch(
            ShortKpiSpec spec,
            PeriodInfo periodInfo,
            ParsedValues parsed,
            Integer sampleSize,
            boolean sharedDenominator,
            String sourceMode,
            String batchLabel,
            String sourceOrgId,
            String sourceOrgName,
            String fileName,
            String fileSha256,
            String notes,
            Integer actorId,
            String actorName) {
        KpiBatchLedgerService.IncomingBatch in = new KpiBatchLedgerService.IncomingBatch();
        in.kpiCode = spec.kpiCode;
        in.periodCode = periodInfo.periodCode;
        in.reportPeriodLabel = periodInfo.label;
        in.inputProfile = KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT;
        in.shortShape = spec.shape;
        in.numerator = parsed.numerator;
        in.denominator = parsed.denominator;
        in.scoreValue = parsed.scoreValue;
        in.sampleSize = sampleSize != null && sampleSize > 0 ? sampleSize : null;
        in.sharedDenominator = sharedDenominator;
        in.computedValue = parsed.computedValue;
        in.rowCount = 1;
        in.sourceMode = sourceMode;
        in.batchLabel = batchLabel;
        // Dashboard short-form (ADMIN_SHORT) submissions represent the institution-level
        // value and must not be attributed to the admin's own department.
        in.sourceOrgId = null;
        in.sourceOrgName = null;
        in.fileName = fileName;
        in.fileSha256 = fileSha256;
        in.notes = notes;
        in.uploadedBy = actorId;
        in.uploadedByName = actorName;
        return in;
    }

    private ResponseEntity<String> processBatchSubmission(
            ShortKpiSpec spec,
            PeriodInfo periodInfo,
            KpiBatchLedgerService.IncomingBatch incoming,
            KpiBatchLedgerService.UploadMode requestedMode,
            String targetBatchId,
            boolean dryRun,
            boolean confirmWarnings,
            boolean confirmOverride,
            String entrySource,
            String sourceLabel) {

        KpiBatchLedgerService svc = ledger();

        // 0. Block mutations on approved/locked periods
        if (!dryRun && svc.isPeriodApproved(spec.kpiCode, periodInfo.periodCode)) {
            return jsonPeriodApprovedError(spec.kpiCode, periodInfo.periodCode);
        }

        // 1. Lazily seed pre-V109 entry into batch ledger if needed
        ensureLegacySeededIfNeeded(spec, periodInfo.periodCode);

        List<KpiBatchLedgerService.BatchRecord> activeBatches = svc.listBatches(
                spec.kpiCode, periodInfo.periodCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT, false
        );

        // 2. Evaluate preview & all 6-layer guardrails
        KpiBatchLedgerService.PreviewReport preview = svc.evaluatePreview(
                incoming, requestedMode, targetBatchId, activeBatches
        );

        // Also check V108 DEPT_LONG conflict so preview modal can surface it upfront
        KpiSourcePrecedenceService.ConflictCheckResult deptConflict = sourcePrecedenceService.checkConflict(
                spec.kpiCode,
                periodInfo.periodCode,
                KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                confirmOverride
        );

        // 3. Dry-run returns full non-mutating projection & guardrail warnings
        if (dryRun) {
            JSONObject out = new JSONObject();
            out.put("status", "PREVIEW");
            out.put("kpi_code", spec.kpiCode);
            out.put("period_code", periodInfo.periodCode);
            out.put("report_period_label", periodInfo.label);
            out.put("unit", spec.unit);
            out.put("is_period_approved", svc.isPeriodApproved(spec.kpiCode, periodInfo.periodCode));
            out.put("preview", KpiBatchLedgerService.previewToJson(preview));
            out.put("requires_confirm_override", deptConflict.conflict);
            if (deptConflict.conflict) {
                out.put("dept_long_conflict_message", deptConflict.message);
                out.put("existing_profile", deptConflict.existingProfile);
                out.put("existing_value", deptConflict.existingValue != null ? deptConflict.existingValue : JSONObject.NULL);
            }
            return jsonOk(out);
        }

        // 4. Explicit Intent Gate: >= 1 active batch exists and upload_mode omitted -> HTTP 409 MODE_REQUIRED
        if (preview.requiresModeSelection) {
            JSONObject body = new JSONObject();
            body.put("status", "CONFLICT");
            body.put("conflict_type", "MODE_REQUIRED");
            body.put("period_code", periodInfo.periodCode);
            body.put("message", "Kỳ này đã có " + activeBatches.size()
                    + " đợt dữ liệu. Vui lòng chọn rõ chế độ Cộng dồn thêm đợt mới, Thay thế 1 đợt, hoặc Ghi đè toàn bộ kỳ.");
            body.put("preview", KpiBatchLedgerService.previewToJson(preview));
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(body.toString());
        }

        // 5. Hard validation errors (e.g. APPEND on REPLACE_ONLY, num > den, missing sample_size)
        if (preview.hasHardErrors()) {
            JSONObject body = new JSONObject();
            body.put("status", "ERROR");
            body.put("message", preview.hardErrors.get(0).message);
            body.put("preview", KpiBatchLedgerService.previewToJson(preview));
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(body.toString());
        }

        // 6. Soft warnings require explicit confirmation (duplicate SHA-256, filename/org collision, denominator trap, etc.)
        if (preview.hasWarnings() && !confirmWarnings) {
            JSONObject body = new JSONObject();
            body.put("status", "CONFLICT");
            body.put("conflict_type", "WARNINGS_REQUIRE_CONFIRMATION");
            body.put("period_code", periodInfo.periodCode);
            body.put("message", preview.warnings.get(0).message);
            body.put("preview", KpiBatchLedgerService.previewToJson(preview));
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(body.toString());
        }

        // 7. V108 source precedence guard (overriding DEPT_LONG without confirm_override)
        if (deptConflict.conflict) {
            return jsonConflict(deptConflict, periodInfo.periodCode);
        }

        // 8. Commit batch to ledger, materialize summary, and sync kpi_data_points
        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) {
            ackCodes.add(w.code);
        }
        KpiBatchLedgerService.CommitOutcome committed = svc.commitBatch(
                incoming, preview.effectiveMode, targetBatchId, ackCodes
        );

        KpiBatchLedgerService.AggregateSnapshot agg = committed.aggregate;
        String effectiveSourceLabel = committed.activeBatches.size() > 1
                ? ("Tổng hợp từ " + committed.activeBatches.size() + " đợt")
                : sourceLabel;
        ParsedValues aggValues = new ParsedValues(
                agg.numerator, agg.denominator, agg.scoreValue, agg.computedValue, null
        );
        String autoNote = buildCalcNote(spec, aggValues, effectiveSourceLabel);
        String finalNotes = (incoming.notes != null && !incoming.notes.isEmpty())
                ? (incoming.notes + " | " + autoNote)
                : autoNote;

        String latestFileName = committed.activeBatches.size() == 1
                ? incoming.fileName
                : (committed.activeBatches.size() + " đợt dữ liệu");
        upsertShortEntry(
                spec, periodInfo, aggValues,
                incoming.sourceMode, latestFileName, finalNotes,
                incoming.uploadedBy, committed.activeBatches.size(), agg.sampleSize, agg.sharedDenominator
        );

        KpiSourcePrecedenceService.SyncOutcome syncOutcome = sourcePrecedenceService.applyShortFormValue(
                spec.kpiCode,
                periodInfo.periodCode,
                agg.computedValue,
                finalNotes,
                entrySource,
                incoming.uploadedBy
        );

        JSONObject payload = buildDataResponse(spec, periodInfo.periodCode);
        payload.put("status", "SUCCESS");
        payload.put("operation_id", committed.operationId);
        payload.put("upload_mode", committed.uploadMode.name());
        payload.put("created_batch", KpiBatchLedgerService.batchToJson(committed.createdBatch));
        payload.put("active_batch_count", committed.activeBatches.size());
        payload.put("active_value", agg.computedValue);
        payload.put("calc_note", autoNote);
        payload.put("overrode_dept_long", syncOutcome.overrodeDeptLong);
        payload.put("message", buildCommitMessage(spec, committed, syncOutcome.overrodeDeptLong));
        return jsonOk(payload);
    }

    private String buildCommitMessage(
            ShortKpiSpec spec,
            KpiBatchLedgerService.CommitOutcome committed,
            boolean overrodeDeptLong) {
        String suffix = overrodeDeptLong ? " (đã bảo lưu dữ liệu của đơn vị)." : ".";
        if (committed.uploadMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH) {
            return "Đã thay thế Đợt #" + committed.createdBatch.batchNo + " cho " + spec.kpiCode
                    + " — tổng hợp hiện tại: " + formatNum(committed.aggregate.computedValue) + suffix;
        }
        if (committed.uploadMode == KpiBatchLedgerService.UploadMode.REPLACE_ALL && !committed.archivedBatchIds.isEmpty()) {
            return "Đã ghi đè toàn bộ " + committed.archivedBatchIds.size() + " đợt cũ cho " + spec.kpiCode
                    + " (các đợt cũ đã lưu trong Lịch sử để khôi phục nếu cần)" + suffix;
        }
        if (committed.activeBatches.size() > 1) {
            return "Đã cộng dồn Đợt #" + committed.createdBatch.batchNo + " cho " + spec.kpiCode
                    + " (tổng hợp " + committed.activeBatches.size() + " đợt = "
                    + formatNum(committed.aggregate.computedValue) + ")" + suffix;
        }
        return "Đã lưu số liệu cho " + spec.kpiCode + suffix;
    }

    private String materializeAggregateToSummaryAndKpi(
            ShortKpiSpec spec,
            PeriodInfo periodInfo,
            KpiBatchLedgerService.AggregateSnapshot agg,
            List<KpiBatchLedgerService.BatchRecord> activeBatches,
            Integer actorId) {
        ParsedValues aggValues = new ParsedValues(
                agg.numerator, agg.denominator, agg.scoreValue, agg.computedValue, null
        );
        String sourceLabel = activeBatches.size() > 1
                ? ("Tổng hợp từ " + activeBatches.size() + " đợt")
                : "Tổng hợp đợt đang hoạt động";
        String autoNote = buildCalcNote(spec, aggValues, sourceLabel);
        String fileSummary = activeBatches.size() == 1
                ? activeBatches.get(0).fileName
                : (activeBatches.size() + " đợt dữ liệu");
        String sourceMode = activeBatches.size() == 1 && activeBatches.get(0).sourceMode != null
                ? activeBatches.get(0).sourceMode
                : "EXCEL_UPLOAD";

        upsertShortEntry(
                spec, periodInfo, aggValues, sourceMode, fileSummary, autoNote,
                actorId, activeBatches.size(), agg.sampleSize, agg.sharedDenominator
        );
        sourcePrecedenceService.applyShortFormValue(
                spec.kpiCode, periodInfo.periodCode, agg.computedValue, autoNote, "ADMIN_SHORT_BATCH_RECOMPUTE", actorId
        );
        return autoNote;
    }

    private void ensureLegacySeededIfNeeded(ShortKpiSpec spec, String periodCode) {
        if (jdbcTemplate == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, numerator, denominator, score_value, "
                            + "computed_value, source_mode, file_name, notes, updated_by "
                            + "FROM dbo.kpi_short_form_entries WHERE kpi_code = ? AND period_code = ?",
                    spec.kpiCode, periodCode
            );
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            Double computed = r.get("computed_value") instanceof Number ? ((Number) r.get("computed_value")).doubleValue() : null;
            if (computed == null) return;
            ledger().ensureLegacyShortFormSeeded(
                    spec.kpiCode,
                    periodCode,
                    r.get("report_period_label") != null ? String.valueOf(r.get("report_period_label")) : periodCode,
                    spec.shape,
                    r.get("numerator") instanceof Number ? ((Number) r.get("numerator")).doubleValue() : null,
                    r.get("denominator") instanceof Number ? ((Number) r.get("denominator")).doubleValue() : null,
                    r.get("score_value") instanceof Number ? ((Number) r.get("score_value")).doubleValue() : null,
                    computed,
                    r.get("source_mode") != null ? String.valueOf(r.get("source_mode")) : "MANUAL_DIRECT",
                    r.get("file_name") != null ? String.valueOf(r.get("file_name")) : null,
                    r.get("notes") != null ? String.valueOf(r.get("notes")) : null,
                    r.get("updated_by") instanceof Number ? ((Number) r.get("updated_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededIfNeeded skipped for {} ({}): {}", spec.kpiCode, periodCode, e.getMessage());
        }
    }

    private ResponseEntity<String> jsonPeriodApprovedError(String kpiCode, String periodCode) {
        JSONObject body = new JSONObject();
        body.put("status", "CONFLICT");
        body.put("conflict_type", "PERIOD_APPROVED");
        body.put("period_code", periodCode);
        body.put("message", "Chỉ số " + kpiCode + " (" + periodCode
                + ") đã được phê duyệt/khóa. Vui lòng mở khóa trước khi thêm, thay thế, xóa hoặc khôi phục đợt dữ liệu.");
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    // -------------------------------------------------------------------------
    // Helpers: Validation, Excel Parsing, Persistence, Response Building
    // -------------------------------------------------------------------------
    private static final class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private static final class ParsedValues {
        final Double numerator;
        final Double denominator;
        final Double scoreValue;
        final double computedValue;
        final String error;

        ParsedValues(Double numerator, Double denominator, Double scoreValue, double computedValue, String error) {
            this.numerator = numerator;
            this.denominator = denominator;
            this.scoreValue = scoreValue;
            this.computedValue = computedValue;
            this.error = error;
        }

        static ParsedValues error(String msg) {
            return new ParsedValues(null, null, null, 0.0, msg);
        }
    }

    private static final class ExcelParseResult {
        final PeriodInfo periodInfo;
        final ParsedValues values;
        final List<String> discoveredPeriods;
        final Integer sampleSize;
        final String notes;
        final String error;

        ExcelParseResult(PeriodInfo periodInfo, ParsedValues values, List<String> discoveredPeriods, Integer sampleSize, String notes, String error) {
            this.periodInfo = periodInfo;
            this.values = values;
            this.discoveredPeriods = discoveredPeriods;
            this.sampleSize = sampleSize;
            this.notes = notes;
            this.error = error;
        }

        static ExcelParseResult error(String msg) {
            return new ExcelParseResult(null, null, List.of(), null, null, msg);
        }
    }

    private ParsedValues extractValuesFromPayload(ShortKpiSpec spec, Map<String, Object> body) {
        if (body == null) return ParsedValues.error("Dữ liệu gửi lên không hợp lệ.");

        if (spec.shape == ShortShape.SCORE) {
            Double score = parseDoubleObj(body.get("score_value") != null ? body.get("score_value") : body.get("average_score"));
            if (score == null) {
                return ParsedValues.error("Vui lòng nhập " + spec.numeratorLabel + " hợp lệ (từ 1.00 đến 5.00).");
            }
            if (score < 1.0 || score > 5.0) {
                return ParsedValues.error("Điểm trung bình (" + formatNum(score) + ") phải nằm trong khoảng từ 1.00 đến 5.00.");
            }
            double rounded = round2(score);
            return new ParsedValues(null, null, rounded, rounded, null);
        }

        if (spec.shape == ShortShape.COUNT) {
            Object rawCount = body.get("count") != null ? body.get("count") : body.get("numerator");
            Double count = parseDoubleObj(rawCount);
            if (count == null || count < 0) {
                return ParsedValues.error("Vui lòng nhập " + spec.numeratorLabel + " hợp lệ (>= 0).");
            }
            double rounded = round2(count);
            return new ParsedValues(rounded, null, null, rounded, null);
        }

        // RATIO or AVG_RATIO
        Double num = parseDoubleObj(body.get("numerator"));
        Double den = parseDoubleObj(body.get("denominator"));
        if (num == null || num < 0) {
            return ParsedValues.error("Vui lòng nhập " + spec.numeratorLabel + " hợp lệ (>= 0).");
        }
        if (den == null || den <= 0) {
            return ParsedValues.error("Vui lòng nhập " + spec.denominatorLabel + " hợp lệ (> 0).");
        }
        if ("T1.01".equals(spec.kpiCode)) {
            if (Math.floor(num) != num) {
                return ParsedValues.error(spec.numeratorLabel + " phải là số nguyên không âm.");
            }
            if (Math.floor(den) != den) {
                return ParsedValues.error(spec.denominatorLabel + " phải là số nguyên dương (> 0).");
            }
        }
        if ("H4.08".equals(spec.kpiCode)) {
            if (Math.floor(num) != num) {
                return ParsedValues.error(spec.numeratorLabel + " phải là số nguyên không âm.");
            }
            if (Math.floor(den) != den) {
                return ParsedValues.error(spec.denominatorLabel + " phải là số nguyên dương (> 0).");
            }
            if (den <= num) {
                return ParsedValues.error(spec.denominatorLabel + " (" + formatNum(den) + ") phải lớn hơn "
                        + spec.numeratorLabel + " (" + formatNum(num) + ").");
            }
        }
        if (spec.shape == ShortShape.RATIO && num > den) {
            return ParsedValues.error(spec.numeratorLabel + " (" + formatNum(num) + ") không được lớn hơn "
                    + spec.denominatorLabel + " (" + formatNum(den) + ").");
        }
        double computed = spec.shape == ShortShape.RATIO
                ? round2((num * 100.0) / den)
                : round2(num / den);
        return new ParsedValues(round2(num), round2(den), null, computed, null);
    }

    private ExcelParseResult parseShortWorkbook(byte[] bytes, ShortKpiSpec spec, String fallbackPeriod) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
            Sheet dataSheet = findFirstDataSheet(wb);
            if (dataSheet == null) {
                return ExcelParseResult.error("Tệp Excel không có sheet dữ liệu hợp lệ.");
            }

            int headerRowIdx = -1;
            int colTerm = -1, colQuarter = -1, colPeriod = -1;
            int colNum = -1, colDen = -1, colSample = -1, colNotes = -1;

            int maxScan = Math.min(10, dataSheet.getLastRowNum());
            for (int r = 0; r <= maxScan; r++) {
                Row row = dataSheet.getRow(r);
                if (row == null) continue;
                int nonEmptyCells = 0;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (!h.isEmpty()) nonEmptyCells++;
                }
                if (nonEmptyCells < 2) continue;

                int rTerm = -1, rQuarter = -1, rPeriod = -1, rNum = -1, rDen = -1, rSample = -1, rNotes = -1;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.isEmpty() || h.equals("stt") || h.startsWith("bieu mau") || h.startsWith("hoc vien")) continue;
                    if (rTerm < 0 && h.contains("hoc ky")) {
                        rTerm = c;
                    } else if (rQuarter < 0 && (h.startsWith("quy") || h.contains("quarter"))) {
                        rQuarter = c;
                    } else if (rPeriod < 0 && (h.contains("nam hoc") || h.contains("ky bao cao")
                            || h.contains("nam / ky") || h.equals("nam") || h.startsWith("nam ("))) {
                        rPeriod = c;
                    } else if (rNotes < 0 && h.contains("ghi chu")) {
                        rNotes = c;
                    } else if (spec.shape == ShortShape.SCORE && rSample < 0
                            && (h.contains("so phieu") || h.contains("co mau") || h.contains("luot khao sat") || h.contains("so nguoi"))) {
                        rSample = c;
                    } else {
                        if (rNum < 0 && matchesAny(h, spec.numeratorKeywords)) {
                            rNum = c;
                        } else if (rDen < 0 && matchesAny(h, spec.denominatorKeywords)) {
                            rDen = c;
                        }
                    }
                }
                boolean foundRequired = (spec.shape == ShortShape.SCORE || spec.shape == ShortShape.COUNT)
                        ? (rNum >= 0)
                        : (rNum >= 0 && rDen >= 0);
                if (foundRequired) {
                    headerRowIdx = r;
                    colTerm = rTerm;
                    colQuarter = rQuarter;
                    colPeriod = rPeriod;
                    colNum = rNum;
                    colDen = rDen;
                    colSample = rSample;
                    colNotes = rNotes;
                    break;
                }
            }

            if (headerRowIdx < 0) {
                return ExcelParseResult.error("Không tìm thấy các cột dữ liệu chuẩn cho chỉ số " + spec.kpiCode
                        + " trong tệp Excel. Vui lòng sử dụng đúng tệp mẫu.");
            }

            List<String> discoveredPeriods = new ArrayList<>();
            PeriodInfo selectedPeriod = null;
            ParsedValues parsedValues = null;
            Integer parsedSampleSize = null;
            String parsedNotes = "";

            for (int r = headerRowIdx + 1; r <= dataSheet.getLastRowNum(); r++) {
                Row row = dataSheet.getRow(r);
                if (row == null) continue;

                String firstText = normalizeText(getCellString(row.getCell(0), evaluator));
                if (firstText.startsWith("ghi chu") || firstText.startsWith("luu y") || firstText.startsWith("tong")) {
                    break;
                }

                String termRaw = colTerm >= 0 ? getCellString(row.getCell(colTerm), evaluator) : "";
                String quarterRaw = colQuarter >= 0 ? getCellString(row.getCell(colQuarter), evaluator) : "";
                String periodRaw = colPeriod >= 0 ? getCellString(row.getCell(colPeriod), evaluator) : "";
                Double numVal = parseDoubleCell(row.getCell(colNum), evaluator);
                Double denVal = colDen >= 0 ? parseDoubleCell(row.getCell(colDen), evaluator) : null;
                Double sampleVal = colSample >= 0 ? parseDoubleCell(row.getCell(colSample), evaluator) : null;

                // Skip empty rows (or pre-filled cycle rows with no numeric input)
                if (numVal == null && denVal == null) {
                    continue;
                }

                if ("H4.08".equals(spec.kpiCode)) {
                    String trimmedYear = periodRaw != null ? periodRaw.trim() : "";
                    if (!trimmedYear.matches("^\\d{4}$")) {
                        return ExcelParseResult.error("Dòng " + (r + 1) + ": Cột Năm phải đúng định dạng yyyy (4 chữ số, ví dụ: 2026).");
                    }
                    int yrInt = Integer.parseInt(trimmedYear);
                    if (yrInt < 2000 || yrInt > 2100) {
                        return ExcelParseResult.error("Dòng " + (r + 1) + ": Cột Năm phải nằm trong khoảng 2000 đến 2100.");
                    }
                }

                String combinedPeriod = combineCycleCells(termRaw, quarterRaw, periodRaw, fallbackPeriod);
                PeriodInfo pi = normalizePeriod(combinedPeriod, spec.cycleType);
                discoveredPeriods.add(pi.periodCode);

                Map<String, Object> syntheticBody = new HashMap<>();
                if (spec.shape == ShortShape.SCORE) {
                    syntheticBody.put("score_value", numVal);
                } else if (spec.shape == ShortShape.COUNT) {
                    syntheticBody.put("count", numVal);
                } else {
                    syntheticBody.put("numerator", numVal);
                    syntheticBody.put("denominator", denVal);
                }

                ParsedValues pv = extractValuesFromPayload(spec, syntheticBody);
                if (pv.error != null) {
                    return ExcelParseResult.error("Dòng " + (r + 1) + ": " + pv.error);
                }

                selectedPeriod = pi;
                parsedValues = pv;
                if (sampleVal != null && sampleVal > 0) {
                    parsedSampleSize = (int) Math.round(sampleVal);
                }
                if (colNotes >= 0) {
                    parsedNotes = getCellString(row.getCell(colNotes), evaluator);
                }
            }

            if (parsedValues == null || selectedPeriod == null) {
                return ExcelParseResult.error("Không tìm thấy dòng số liệu nào đã được điền trong tệp Excel.");
            }

            return new ExcelParseResult(selectedPeriod, parsedValues, discoveredPeriods, parsedSampleSize, parsedNotes, null);
        }
    }

    private void upsertShortEntry(
            ShortKpiSpec spec,
            PeriodInfo period,
            ParsedValues vals,
            String sourceMode,
            String fileName,
            String notes,
            Integer actorId,
            int activeBatchCount,
            Integer sampleSize,
            boolean sharedDenominator) {

        try {
            int updated = jdbcTemplate.update(
                    "UPDATE dbo.kpi_short_form_entries "
                            + "SET report_period_label = ?, short_shape = ?, numerator = ?, denominator = ?, "
                            + "    score_value = ?, computed_value = ?, source_mode = ?, file_name = ?, "
                            + "    notes = ?, updated_by = ?, updated_at = SYSDATETIME(), "
                            + "    active_batch_count = ?, sample_size = ?, shared_denominator = ? "
                            + "WHERE kpi_code = ? AND period_code = ?",
                    period.label,
                    spec.shape.name(),
                    vals.numerator,
                    vals.denominator,
                    vals.scoreValue,
                    vals.computedValue,
                    sourceMode,
                    fileName,
                    notes,
                    actorId,
                    activeBatchCount,
                    sampleSize,
                    sharedDenominator ? 1 : 0,
                    spec.kpiCode,
                    period.periodCode
            );

            if (updated == 0) {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_short_form_entries "
                                + "(kpi_code, period_code, report_period_label, short_shape, numerator, denominator, "
                                + " score_value, computed_value, source_mode, file_name, notes, updated_by, updated_at, "
                                + " active_batch_count, sample_size, shared_denominator) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), ?, ?, ?)",
                        spec.kpiCode,
                        period.periodCode,
                        period.label,
                        spec.shape.name(),
                        vals.numerator,
                        vals.denominator,
                        vals.scoreValue,
                        vals.computedValue,
                        sourceMode,
                        fileName,
                        notes,
                        actorId,
                        activeBatchCount,
                        sampleSize,
                        sharedDenominator ? 1 : 0
                );
            }
        } catch (Exception e) {
            // Graceful fallback before V109 columns are applied on kpi_short_form_entries
            int updated = jdbcTemplate.update(
                    "UPDATE dbo.kpi_short_form_entries "
                            + "SET report_period_label = ?, short_shape = ?, numerator = ?, denominator = ?, "
                            + "    score_value = ?, computed_value = ?, source_mode = ?, file_name = ?, "
                            + "    notes = ?, updated_by = ?, updated_at = SYSDATETIME() "
                            + "WHERE kpi_code = ? AND period_code = ?",
                    period.label,
                    spec.shape.name(),
                    vals.numerator,
                    vals.denominator,
                    vals.scoreValue,
                    vals.computedValue,
                    sourceMode,
                    fileName,
                    notes,
                    actorId,
                    spec.kpiCode,
                    period.periodCode
            );

            if (updated == 0) {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_short_form_entries "
                                + "(kpi_code, period_code, report_period_label, short_shape, numerator, denominator, "
                                + " score_value, computed_value, source_mode, file_name, notes, updated_by, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())",
                        spec.kpiCode,
                        period.periodCode,
                        period.label,
                        spec.shape.name(),
                        vals.numerator,
                        vals.denominator,
                        vals.scoreValue,
                        vals.computedValue,
                        sourceMode,
                        fileName,
                        notes,
                        actorId
                );
            }
        }
    }

    private JSONObject buildDataResponse(ShortKpiSpec spec, String activePeriodCode) {
        JSONObject out = new JSONObject();
        out.put("kpi_code", spec.kpiCode);
        out.put("title", spec.title);
        out.put("short_shape", spec.shape.name());
        out.put("cycle_type", spec.cycleType);
        out.put("numerator_label", spec.numeratorLabel);
        out.put("denominator_label", spec.denominatorLabel != null ? spec.denominatorLabel : JSONObject.NULL);
        out.put("unit", spec.unit);
        out.put("template_filename", spec.templateFilename);
        out.put("active_period_code", activePeriodCode);

        KpiBatchPolicyRegistry.AccumulationPolicy policy =
                KpiBatchPolicyRegistry.getPolicy(spec.kpiCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT);
        out.put("accumulation_policy", policy.name());
        out.put("accumulation_policy_label", KpiBatchPolicyRegistry.getPolicyLabelVi(policy));

        ensureLegacySeededIfNeeded(spec, activePeriodCode);

        KpiBatchLedgerService svc = ledger();
        List<KpiBatchLedgerService.BatchRecord> allBatches = svc.listBatches(
                spec.kpiCode, activePeriodCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT, true
        );
        List<KpiBatchLedgerService.BatchRecord> activeBatches = new ArrayList<>();
        JSONArray activeBatchesArr = new JSONArray();
        JSONArray archivedBatchesArr = new JSONArray();
        for (KpiBatchLedgerService.BatchRecord b : allBatches) {
            if (KpiBatchLedgerService.STATUS_ACTIVE.equals(b.status)) {
                activeBatches.add(b);
                activeBatchesArr.put(KpiBatchLedgerService.batchToJson(b));
            } else {
                archivedBatchesArr.put(KpiBatchLedgerService.batchToJson(b));
            }
        }
        boolean allActiveHaveSample = !activeBatches.isEmpty()
                && activeBatches.stream().allMatch(b -> b.sampleSize != null && b.sampleSize > 0);
        boolean appendAllowed = KpiBatchPolicyRegistry.isAppendAllowed(
                spec.kpiCode, KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT,
                activeBatches.isEmpty() || allActiveHaveSample
        );
        out.put("append_allowed", appendAllowed);
        out.put("append_disabled_reason", appendAllowed ? JSONObject.NULL : KpiBatchPolicyRegistry.getAppendDisabledReason(policy));
        out.put("is_period_approved", svc.isPeriodApproved(spec.kpiCode, activePeriodCode));
        out.put("active_batch_count", activeBatches.size());
        out.put("batches", activeBatchesArr);
        out.put("archived_batches", archivedBatchesArr);

        List<Map<String, Object>> dbRows = Collections.emptyList();
        try {
            dbRows = jdbcTemplate.queryForList(
                    "SELECT id, kpi_code, period_code, report_period_label, short_shape, numerator, denominator, "
                            + "score_value, computed_value, source_mode, file_name, notes, updated_by, updated_at "
                            + "FROM dbo.kpi_short_form_entries WHERE kpi_code = ? ORDER BY period_code DESC",
                    spec.kpiCode
            );
        } catch (Exception e) {
            log.debug("Could not query kpi_short_form_entries for {}: {}", spec.kpiCode, e.getMessage());
        }

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        String activeKey = KpiPeriodValidationHelper.canonicalKey(activePeriodCode);

        for (Map<String, Object> r : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = r.get("period_code") != null ? String.valueOf(r.get("period_code")) : "";
            jo.put("id", r.get("id"));
            jo.put("kpi_code", r.get("kpi_code"));
            jo.put("period_code", pCode);
            jo.put("report_period_label", r.get("report_period_label") != null ? r.get("report_period_label") : pCode);
            jo.put("short_shape", r.get("short_shape"));
            jo.put("numerator", r.get("numerator") != null ? ((Number) r.get("numerator")).doubleValue() : JSONObject.NULL);
            jo.put("denominator", r.get("denominator") != null ? ((Number) r.get("denominator")).doubleValue() : JSONObject.NULL);
            jo.put("score_value", r.get("score_value") != null ? ((Number) r.get("score_value")).doubleValue() : JSONObject.NULL);
            jo.put("computed_value", r.get("computed_value") != null ? ((Number) r.get("computed_value")).doubleValue() : 0.0);
            jo.put("source_mode", r.get("source_mode"));
            jo.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            jo.put("notes", r.get("notes") != null ? r.get("notes") : "");
            jo.put("updated_at", r.get("updated_at") != null ? String.valueOf(r.get("updated_at")) : "");
            rowsArr.put(jo);

            if (activeRow == null && KpiPeriodValidationHelper.canonicalKey(pCode).equals(activeKey)) {
                activeRow = jo;
            }
        }

        out.put("rows", rowsArr);
        out.put("active_row", activeRow != null ? activeRow : JSONObject.NULL);

        KpiSourcePrecedenceService.PeriodSourceStatus srcStatus =
                sourcePrecedenceService.getPeriodSourceStatus(spec.kpiCode, activePeriodCode);
        JSONObject statusJson = new JSONObject();
        if (srcStatus != null) {
            statusJson.put("active_input_profile", srcStatus.activeProfile);
            statusJson.put("actual_value", srcStatus.actualValue != null ? srcStatus.actualValue : JSONObject.NULL);
            statusJson.put("is_auto_locked", srcStatus.isAutoLocked);
            statusJson.put("has_dept_long_backup", srcStatus.hasDeptLongBackup);
            statusJson.put("dept_long_backup_value", srcStatus.deptLongBackupValue != null ? srcStatus.deptLongBackupValue : JSONObject.NULL);
            statusJson.put("dept_long_backup_notes", srcStatus.deptLongBackupNotes != null ? srcStatus.deptLongBackupNotes : JSONObject.NULL);
        } else {
            statusJson.put("active_input_profile", JSONObject.NULL);
            statusJson.put("has_dept_long_backup", false);
        }
        out.put("source_status", statusJson);
        return out;
    }

    private String buildCalcNote(ShortKpiSpec spec, ParsedValues vals, String sourceLabel) {
        if (spec.shape == ShortShape.SCORE) {
            return spec.kpiCode + " (" + sourceLabel + "): Điểm trung bình = " + formatNum(vals.scoreValue) + "/5.00";
        }
        if (spec.shape == ShortShape.COUNT) {
            return spec.kpiCode + " (" + sourceLabel + "): " + spec.numeratorLabel + " = " + formatNum(vals.numerator);
        }
        if (spec.shape == ShortShape.AVG_RATIO) {
            return spec.kpiCode + " (" + sourceLabel + "): " + formatNum(vals.numerator) + " / " + formatNum(vals.denominator)
                    + " = " + formatNum(vals.computedValue) + " " + spec.unit;
        }
        return spec.kpiCode + " (" + sourceLabel + "): " + formatNum(vals.numerator) + "/" + formatNum(vals.denominator)
                + " (" + formatNum(vals.computedValue) + "%)";
    }

    private PeriodInfo normalizePeriod(String raw, String cycleType) {
        String candidate = raw != null ? raw.trim() : "";
        String key = KpiPeriodValidationHelper.canonicalKey(candidate);
        if (key.startsWith("TERM:")) {
            String[] p = key.split(":");
            return new PeriodInfo("TERM_" + p[1] + "_" + p[2], p[2] + " " + p[1]);
        }
        if (key.startsWith("QUARTER:")) {
            String[] p = key.split(":");
            return new PeriodInfo("QUARTERLY_" + p[1] + "_" + p[2], p[2] + "/" + p[1]);
        }
        if (key.startsWith("SY:")) {
            String sy = key.substring(3);
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }
        if (key.startsWith("YEAR:")) {
            String yr = key.substring(5);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }
        int nowYear = Year.now().getValue();
        if ("annual".equals(cycleType)) {
            return new PeriodInfo("ANNUAL_" + nowYear, String.valueOf(nowYear));
        }
        String defaultSy = nowYear + "-" + (nowYear + 1);
        if ("term".equals(cycleType)) {
            return new PeriodInfo("TERM_" + defaultSy + "_HK1", "HK1 " + defaultSy);
        }
        if ("quarterly".equals(cycleType)) {
            return new PeriodInfo("QUARTERLY_" + nowYear + "_Q1", "Q1/" + nowYear);
        }
        return new PeriodInfo("SCHOOLYEAR_" + defaultSy, defaultSy);
    }

    private String combineCycleCells(String termRaw, String quarterRaw, String periodRaw, String fallback) {
        if (!termRaw.isEmpty() && !periodRaw.isEmpty()) return termRaw + " " + periodRaw;
        if (!quarterRaw.isEmpty() && !periodRaw.isEmpty()) return quarterRaw + "/" + periodRaw;
        if (!periodRaw.isEmpty()) return periodRaw;
        return fallback != null ? fallback : "";
    }

    private Sheet findFirstDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String norm = normalizeText(s.getSheetName());
            if (!norm.contains("huong") && !norm.contains("guide")) {
                return s;
            }
        }
        return wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
    }

    private boolean matchesAny(String normalizedHeader, List<String> keywords) {
        for (String kw : keywords) {
            if (normalizedHeader.contains(kw)) return true;
        }
        return false;
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return "";
                if (cv.getCellType() == CellType.STRING) return cv.getStringValue().trim();
                if (cv.getCellType() == CellType.NUMERIC) {
                    double d = cv.getNumberValue();
                    return (d == Math.floor(d) && !Double.isInfinite(d))
                            ? String.valueOf((long) d)
                            : BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                }
                return "";
            }
            if (type == CellType.STRING) return cell.getStringCellValue().trim();
            if (type == CellType.NUMERIC) {
                double d = cell.getNumericCellValue();
                return (d == Math.floor(d) && !Double.isInfinite(d))
                        ? String.valueOf((long) d)
                        : BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    private Double parseDoubleCell(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                return cell.getNumericCellValue();
            }
            if (cell.getCellType() == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null && cv.getCellType() == CellType.NUMERIC) {
                    return cv.getNumberValue();
                }
            }
            String raw = getCellString(cell, evaluator).replace(",", ".").replaceAll("[^0-9.\\-]", "");
            if (raw.isEmpty()) return null;
            return Double.parseDouble(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private Double parseDoubleObj(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        String s = String.valueOf(raw).trim().replace(",", ".");
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer parseIntObj(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) return ((Number) raw).intValue();
        try {
            String s = String.valueOf(raw).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean parseBoolean(Object raw) {
        if (raw == null) return false;
        if (raw instanceof Boolean) return (Boolean) raw;
        return "true".equalsIgnoreCase(String.valueOf(raw).trim()) || "1".equals(String.valueOf(raw).trim());
    }

    private double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private String formatNum(Double v) {
        if (v == null) return "";
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private ResponseEntity<String> jsonOk(JSONObject body) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    private ResponseEntity<String> jsonError(HttpStatus status, String message) {
        JSONObject err = new JSONObject();
        err.put("status", "ERROR");
        err.put("message", message);
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(err.toString());
    }

    private ResponseEntity<String> jsonConflict(KpiSourcePrecedenceService.ConflictCheckResult conflict, String periodCode) {
        JSONObject body = new JSONObject();
        body.put("status", "CONFLICT");
        body.put("period_code", periodCode);
        body.put("existing_profile", conflict.existingProfile);
        body.put("existing_value", conflict.existingValue != null ? conflict.existingValue : JSONObject.NULL);
        body.put("requires_confirm_override", true);
        body.put("message", conflict.message);
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }
}
