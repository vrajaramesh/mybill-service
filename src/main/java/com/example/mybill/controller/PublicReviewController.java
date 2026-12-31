package com.example.mybill.controller;

import com.example.mybill.dto.Firm;
import com.example.mybill.repository.FirmRepository;
import com.example.mybill.service.ReviewDraftService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Review QR page (srisafabrics.com/review): config (shop name, Google review link, WhatsApp number) and
 * AI drafts. No login. The link per firm comes from ecom.review.google-urls ("srisa=https://g.page/…,other=…").
 */
@RestController
@RequestMapping("/api/public")
public class PublicReviewController {

    private static final Logger log = LoggerFactory.getLogger(PublicReviewController.class);

    private final FirmRepository firmRepository;
    private final JdbcTemplate jdbc;
    private final ReviewDraftService drafts;
    private final Map<String, String> googleUrls;
    private final Map<String, String> shopNames;
    private final Map<String, String> whatsappNumbers;
    private final Map<String, String> placeIds;

    public PublicReviewController(FirmRepository firmRepository, JdbcTemplate jdbc, ReviewDraftService drafts,
                                  @Value("${ecom.review.google-urls:srisa=https://g.page/r/CV34TwHn8O9gEBM/review}") String urls,
                                  @Value("${ecom.review.shop-names:srisa=Srisa Fabrics & Boutique}") String names,
                                  @Value("${ecom.review.whatsapp:srisa=919491647691}") String whatsapp,
                                  @Value("${ecom.review.place-ids:srisa=ChIJD6cEEACVyzsRXfhPAefw72A}") String places) {
        this.firmRepository = firmRepository;
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.googleUrls = parse(urls);
        this.shopNames = parse(names);
        this.whatsappNumbers = parse(whatsapp);
        this.placeIds = parse(places);
    }

    @GetMapping("/{firmCode}/review-config")
    public ResponseEntity<?> config(@PathVariable String firmCode) {
        Optional<Firm> firm = activeFirm(firmCode);
        if (firm.isEmpty()) return ResponseEntity.notFound().build();
        String code = firm.get().getFirmCode().toLowerCase();
        String url = googleUrls.get(code);
        if (url == null) return ResponseEntity.status(404).body(Map.of("error", "Reviews are not set up for this shop"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shopName", shopName(firm.get()));
        out.put("googleReviewUrl", url);
        // Google place id: lets Android phones open the review form in the Google Maps app instead of the browser
        String placeId = placeIds.get(code);
        if (placeId != null) out.put("googlePlaceId", placeId);
        String wa = whatsapp(firm.get().getSchemaName());
        if (wa == null) wa = whatsappNumbers.get(code);
        if (wa != null) out.put("whatsappPhone", wa);
        out.put("bought", ReviewDraftService.BOUGHT.keySet());
        out.put("liked", ReviewDraftService.LIKED.keySet());
        out.put("improve", ReviewDraftService.IMPROVE.keySet());
        return ResponseEntity.ok(out);
    }

    public record DraftRequest(Integer rating, List<String> bought, List<String> liked, List<String> improve,
                               String note, String lang) {}

    @PostMapping("/{firmCode}/review-draft")
    public ResponseEntity<?> draft(@PathVariable String firmCode, @RequestBody DraftRequest body, HttpServletRequest req) {
        Optional<Firm> firm = activeFirm(firmCode);
        if (firm.isEmpty() || !googleUrls.containsKey(firm.get().getFirmCode().toLowerCase())) return ResponseEntity.notFound().build();
        if (body == null || body.rating() == null || body.rating() < 1 || body.rating() > 5) {
            return ResponseEntity.badRequest().body(Map.of("error", "Please choose a star rating"));
        }
        try {
            ReviewDraftService.Draft d = drafts.draft(shopName(firm.get()), body.rating(), body.bought(), body.liked(),
                body.improve(), body.note(), body.lang(), clientIp(req));
            return ResponseEntity.ok(Map.of("text", d.text(), "ai", d.ai()));
        } catch (ReviewDraftService.TooManyDraftsException e) {
            return ResponseEntity.status(429).body(Map.of("error", e.getMessage()));
        }
    }

    /** Taps on "Copy & open Google" / "Tell the owner" — logged only, for the Website Visitors page. */
    @PostMapping("/{firmCode}/review-event")
    public ResponseEntity<?> event(@PathVariable String firmCode, @RequestParam(defaultValue = "") String a,
                                   @RequestParam(defaultValue = "0") int stars) {
        String action = a.matches("google|whatsapp") ? a : "other";
        log.info("ECOM_REVIEW_EVENT firm={} action={} stars={}", firmCode.toLowerCase().trim(), action, Math.max(0, Math.min(5, stars)));
        return ResponseEntity.noContent().build();
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private String shopName(Firm f) {
        return shopNames.getOrDefault(f.getFirmCode().toLowerCase(), f.getFirmName());
    }

    private Optional<Firm> activeFirm(String firmCode) {
        return firmRepository.findByFirmCode(firmCode.toLowerCase().trim())
            .filter(f -> Boolean.TRUE.equals(f.getIsActive()));
    }

    private String whatsapp(String schema) {
        try {
            Boolean has = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = 'firm_settings')",
                Boolean.class, schema);
            if (!Boolean.TRUE.equals(has)) return null;
            List<String> v = jdbc.queryForList(
                "SELECT value FROM \"" + schema + "\".firm_settings WHERE key = 'whatsappPhone'", String.class);
            return v.isEmpty() || v.get(0) == null || v.get(0).isBlank() ? null : v.get(0).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        return req.getRemoteAddr();
    }

    private static Map<String, String> parse(String s) {
        Map<String, String> m = new HashMap<>();
        if (s == null) return m;
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) m.put(part.substring(0, eq).trim().toLowerCase(), part.substring(eq + 1).trim());
        }
        return m;
    }
}
