package com.example.mybill.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Website visitors report from the website's Cloud Run request logs (Cloud Logging API, read-only; the service
 * account needs roles/logging.viewer). Same counting as mybill-ecom/scripts/visitors_report.py:
 *   page load = GET of the shop page (/ or /?...); visitor = one IP; bots, link previews and referrer spam left out;
 *   funnel = IPs that added to cart / asked for a delivery quote / started payment / paid.
 * Cloud Run keeps request logs for 30 days. Results are cached for 10 minutes per firm and period.
 */
@Service
public class EcomVisitorsService {

    private static final Logger log = LoggerFactory.getLogger(EcomVisitorsService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int RETENTION_DAYS = 30;
    private static final long CACHE_MS = 10 * 60 * 1000;

    private static final Pattern BOT_UA = Pattern.compile("bot|crawl|spider|slurp|facebookexternalhit|meta-externalagent|"
        + "whatsapp|preview|curl|python|go-http|headless|uptime|monitor|scan|wget|java/|okhttp|axios|node-fetch|libwww|"
        + "httpclient", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPAM_REF = Pattern.compile("binance\\.com|clashx\\.org|semalt|buttons-for|best-seo|"
        + "dataslug|scriblihelp", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOBILE_UA = Pattern.compile("Mobile|Android|iPhone|iPad");
    private static final String[][] FUNNEL = {
        {"cart", "Added to cart", "/api/public/[^/]+/cart$"},
        {"quote", "Checked delivery", "/api/public/[^/]+/checkout/delivery-quote$"},
        {"order", "Started payment", "/api/public/[^/]+/checkout/create-order$"},
        {"paid", "Paid", "/api/public/[^/]+/checkout/verify$"},
    };

    @Value("${ecom.analytics.project-id:project-0708fb26-e204-4400-ae9}") private String projectId;
    /** firm schema -> Cloud Run service of its website, e.g. firm_srisa:mybill-ecom-srisa */
    @Value("${ecom.analytics.services:firm_srisa:mybill-ecom-srisa}") private String servicesSpec;
    @Value("${ecom.analytics.site:srisafabrics.com}") private String site;

    @Autowired private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private record Cached(Map<String, Object> value, long at) {}
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private GoogleCredentials credentials;

    public static class VisitorsException extends RuntimeException {
        public final int status;
        public VisitorsException(int status, String message) { super(message); this.status = status; }
    }

    public Optional<String> serviceFor(String schema) {
        for (String part : servicesSpec.split(",")) {
            String[] kv = part.trim().split(":");
            if (kv.length == 2 && kv[0].trim().equalsIgnoreCase(schema)) return Optional.of(kv[1].trim());
        }
        return Optional.empty();
    }

    /** month = YYYY-MM, else the last `days` days (1..30) ending today (IST). */
    public Map<String, Object> report(String schema, Integer days, String month, boolean refresh) {
        String service = serviceFor(schema)
            .orElseThrow(() -> new VisitorsException(404, "This firm has no website to report on"));
        LocalDate today = LocalDate.now(IST);
        LocalDate start, end;
        String period;
        if (month != null && !month.isBlank()) {
            YearMonth ym;
            try { ym = YearMonth.parse(month.trim()); } catch (Exception e) { throw new VisitorsException(400, "month must be YYYY-MM"); }
            start = ym.atDay(1);
            end = ym.atEndOfMonth();
            period = ym.format(DateTimeFormatter.ofPattern("MMMM yyyy"));
        } else {
            int d = days == null ? 30 : Math.max(1, Math.min(RETENTION_DAYS, days));
            start = today.minusDays(d - 1);
            end = today;
            period = "Last " + d + " days";
        }
        if (end.isAfter(today)) end = today;
        LocalDate oldest = today.minusDays(RETENTION_DAYS - 1);
        String note = start.isBefore(oldest)
            ? "Logs are kept for 30 days: data before " + oldest.format(DateTimeFormatter.ofPattern("d MMM yyyy")) + " is no longer available."
            : null;
        LocalDate from = start.isBefore(oldest) ? oldest : start;
        if (from.isAfter(end)) throw new VisitorsException(400, "That period is older than the 30 days of logs that are kept");

        String key = schema + "|" + from + "|" + end;
        Cached hit = cache.get(key);
        if (!refresh && hit != null && System.currentTimeMillis() - hit.at() < CACHE_MS) return hit.value();

        Instant since = from.atStartOfDay(IST).toInstant();
        Instant until = end.plusDays(1).atStartOfDay(IST).toInstant();
        String base = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"" + service + "\" "
            + "AND logName:\"run.googleapis.com%2Frequests\" AND timestamp>=\"" + since + "\" AND timestamp<\"" + until + "\" ";
        List<JsonNode> pages = read(base + "AND httpRequest.requestMethod=\"GET\" AND (httpRequest.requestUrl:\"/?\" OR httpRequest.requestUrl=~\"/$\")");
        List<JsonNode> api = read(base + "AND httpRequest.requestMethod=\"POST\" AND httpRequest.requestUrl:\"/api/public/\"");
        List<JsonNode> reviewPages = read(base + "AND httpRequest.requestMethod=\"GET\" AND httpRequest.requestUrl=~\"/review/?(\\\\?|$)\"");

        Map<String, Object> result = aggregate(pages, api, from, end);
        result.put("reviews", reviews(reviewPages, api, from, end));
        result.put("period", period);
        result.put("from", from.toString());
        result.put("to", end.toString());
        result.put("site", site);
        if (note != null) result.put("note", note);
        result.put("generatedAt", ZonedDateTime.now(IST).toString());
        cache.put(key, new Cached(result, System.currentTimeMillis()));
        return result;
    }

    /** Review QR page (/review): people who opened it, made a draft, tapped Google / WhatsApp (unique IPs). */
    private Map<String, Object> reviews(List<JsonNode> pages, List<JsonNode> api, LocalDate from, LocalDate end) {
        Set<String> opened = new HashSet<>(), drafted = new HashSet<>(), google = new HashSet<>(), whatsapp = new HashSet<>();
        for (JsonNode e : pages) {
            JsonNode h = e.path("httpRequest");
            LocalDate day = day(e);
            if (day == null || day.isBefore(from) || day.isAfter(end) || h.path("status").asInt(200) >= 400) continue;
            String ua = h.path("userAgent").asText("");
            if (ua.isBlank() || BOT_UA.matcher(ua).find()) continue;
            opened.add(h.path("remoteIp").asText(""));
        }
        for (JsonNode e : api) {
            JsonNode h = e.path("httpRequest");
            LocalDate day = day(e);
            if (day == null || day.isBefore(from) || day.isAfter(end) || h.path("status").asInt(200) >= 400) continue;
            String url = h.path("requestUrl").asText("");
            String ip = h.path("remoteIp").asText("");
            if (url.matches(".*/api/public/[^/]+/review-draft(\\?.*)?$")) drafted.add(ip);
            else if (url.matches(".*/api/public/[^/]+/review-event\\?.*\\ba=google.*")) google.add(ip);
            else if (url.matches(".*/api/public/[^/]+/review-event\\?.*\\ba=whatsapp.*")) whatsapp.add(ip);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("opened", opened.size());
        m.put("drafted", drafted.size());
        m.put("openedGoogle", google.size());
        m.put("toldOwner", whatsapp.size());
        return m;
    }

    private Map<String, Object> aggregate(List<JsonNode> pages, List<JsonNode> api, LocalDate from, LocalDate end) {
        Map<LocalDate, int[]> views = new TreeMap<>();
        Map<LocalDate, Set<String>> ips = new TreeMap<>();
        for (LocalDate d = from; !d.isAfter(end); d = d.plusDays(1)) { views.put(d, new int[1]); ips.put(d, new HashSet<>()); }
        Map<String, Integer> devices = new LinkedHashMap<>(), landing = new LinkedHashMap<>(), sources = new LinkedHashMap<>();
        Map<String, String> firstSource = new HashMap<>();
        Set<String> all = new HashSet<>();
        int bots = 0, spam = 0;

        for (JsonNode e : pages) {
            JsonNode h = e.path("httpRequest");
            LocalDate day = day(e);
            if (day == null || !views.containsKey(day) || h.path("status").asInt(200) >= 400) continue;
            String ua = h.path("userAgent").asText(""), ref = h.path("referer").asText("");
            if (ua.isBlank() || BOT_UA.matcher(ua).find()) { bots++; continue; }
            if (SPAM_REF.matcher(ref).find()) { spam++; continue; }
            String ip = h.path("remoteIp").asText("");
            views.get(day)[0]++;
            ips.get(day).add(ip);
            all.add(ip);
            String src = source(ref);
            if (!src.equals("Within the website")) firstSource.putIfAbsent(ip, src);
            devices.merge(MOBILE_UA.matcher(ua).find() ? "Phone" : "Computer", 1, Integer::sum);
            String url = h.path("requestUrl").asText("");
            String q = url.contains("?") ? url.substring(url.indexOf('?') + 1) : "";
            String land = q.contains("collection=") ? "A collection link" : q.contains("product=") ? "A product link"
                : q.contains("category=") ? "A category link" : q.contains("fabrics=") ? "A design's fabrics link" : "Home page";
            landing.merge(land, 1, Integer::sum);
        }
        for (String src : firstSource.values()) sources.merge(src, 1, Integer::sum);

        Map<String, Set<String>> funnelIps = new LinkedHashMap<>();
        for (String[] f : FUNNEL) funnelIps.put(f[0], new HashSet<>());
        for (JsonNode e : api) {
            JsonNode h = e.path("httpRequest");
            LocalDate day = day(e);
            if (day == null || !views.containsKey(day) || h.path("status").asInt(200) >= 400) continue;
            String path = h.path("requestUrl").asText("").replaceFirst("^https?://[^/]+", "").split("\\?")[0];
            for (String[] f : FUNNEL) if (path.matches(".*" + f[2])) funnelIps.get(f[0]).add(h.path("remoteIp").asText(""));
        }

        List<Map<String, Object>> daily = new ArrayList<>();
        int totalViews = 0;
        Map<String, Object> best = null;
        for (LocalDate d : views.keySet()) {
            int v = views.get(d)[0], u = ips.get(d).size();
            totalViews += v;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", d.toString());
            row.put("visitors", u);
            row.put("pageLoads", v);
            daily.add(row);
            if (best == null || u > (int) best.get("visitors")) best = row;
        }
        List<Map<String, Object>> funnel = new ArrayList<>();
        funnel.add(Map.of("step", "Visited", "visitors", all.size()));
        for (String[] f : FUNNEL) funnel.add(Map.of("step", f[1], "visitors", funnelIps.get(f[0]).size()));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("visitors", all.size());
        m.put("pageLoads", totalViews);
        m.put("avgVisitorsPerDay", daily.isEmpty() ? 0 : Math.round(daily.stream().mapToInt(r -> (int) r.get("visitors")).sum() * 10.0 / daily.size()) / 10.0);
        m.put("bestDay", best);
        m.put("daily", daily);
        m.put("funnel", funnel);
        m.put("sources", sorted(sources));
        m.put("landing", sorted(landing));
        m.put("devices", sorted(devices));
        m.put("botsLeftOut", bots);
        m.put("spamLeftOut", spam);
        return m;
    }

    private String source(String ref) {
        if (ref == null || ref.isBlank()) return "Direct / WhatsApp / app";
        String host = ref.replaceFirst("^https?://", "").split("/")[0].toLowerCase(Locale.ROOT);
        if (host.contains(site)) return "Within the website";
        String[][] known = {{"instagram", "Instagram"}, {"facebook", "Facebook"}, {"fb.", "Facebook"}, {"google", "Google"},
            {"whatsapp", "WhatsApp"}, {"wa.me", "WhatsApp"}, {"wl.co", "WhatsApp"}, {"youtube", "YouTube"}, {"bing", "Bing"}};
        for (String[] k : known) if (host.contains(k[0])) return k[1];
        return host;
    }

    private static List<Map<String, Object>> sorted(Map<String, Integer> counts) {
        return counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .map(e -> Map.<String, Object>of("name", e.getKey(), "count", e.getValue())).toList();
    }

    private static LocalDate day(JsonNode e) {
        try {
            return Instant.parse(e.path("timestamp").asText()).atZone(IST).toLocalDate();
        } catch (Exception ex) {
            return null;
        }
    }

    // ── Cloud Logging API ───────────────────────────────────────────────────

    /** entries:list for the filter, newest first, all pages (capped at 50 pages of 1000). */
    private List<JsonNode> read(String filter) {
        List<JsonNode> out = new ArrayList<>();
        String pageToken = null;
        int pages = 0;
        try {
            do {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("resourceNames", List.of("projects/" + projectId));
                body.put("filter", filter);
                body.put("orderBy", "timestamp desc");
                body.put("pageSize", 1000);
                if (pageToken != null) body.put("pageToken", pageToken);
                HttpRequest req = HttpRequest.newBuilder(URI.create("https://logging.googleapis.com/v2/entries:list"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + accessToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body))).build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 403) {
                    throw new VisitorsException(503, "mybill-service is not allowed to read the website logs yet "
                        + "(its service account needs the Logs Viewer role)");
                }
                if (resp.statusCode() >= 300) {
                    log.warn("VISITORS_LOGGING_API status={} body={}", resp.statusCode(), abbreviate(resp.body()));
                    throw new VisitorsException(502, "Could not read the website logs (HTTP " + resp.statusCode() + ")");
                }
                JsonNode json = objectMapper.readTree(resp.body());
                json.path("entries").forEach(out::add);
                pageToken = json.path("nextPageToken").asText(null);
                if (pageToken != null && pageToken.isBlank()) pageToken = null;
            } while (pageToken != null && ++pages < 50);
        } catch (VisitorsException e) {
            throw e;
        } catch (Exception e) {
            log.warn("VISITORS_LOGGING_API failed: {}", e.toString());
            throw new VisitorsException(502, "Could not read the website logs: " + e.getMessage());
        }
        return out;
    }

    private synchronized String accessToken() throws Exception {
        if (credentials == null) {
            credentials = GoogleCredentials.getApplicationDefault()
                .createScoped(List.of("https://www.googleapis.com/auth/logging.read"));
        }
        credentials.refreshIfExpired();
        return credentials.getAccessToken().getTokenValue();
    }

    private static String abbreviate(String s) {
        return s == null ? "" : s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
