package com.example.mybill.service;

import com.example.mybill.boutique.courier.CourierException;
import com.example.mybill.boutique.courier.CourierRateService;
import com.example.mybill.boutique.courier.DelhiveryClient;
import com.example.mybill.boutique.payment.AgentEventNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Delhivery courier for website (mybill-ecom) orders, on the same DelhiveryClient / cover rules as WhatsApp orders.
 *
 *   quote  -> at checkout: can Delhivery deliver (prepaid) to the pincode, and the courier charge for the cart
 *             (fabric 111 g per metre = 9 m ≈ 1 kg, products.ship_weight_grams when set; + cover; Delhivery's cost
 *             rounded UP to the next Rs 10). No free delivery. Delhivery off / unreachable -> flat charge.
 *   book   -> staff (Online Orders): shipment (AWB) + pickup request, order SHIPPED, customer told on WhatsApp
 *   label / cancel (before pickup) / plan (what would be booked)
 *   sync   -> every 30 min with the WhatsApp orders' sync: status + location, "out for delivery" and "delivered"
 *             messaged once, DELIVERED set
 */
@Service
public class EcomCourierService {

    private static final Logger log = LoggerFactory.getLogger(EcomCourierService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    public static final String COURIER = "COURIER", PICKUP = "PICKUP", DELHIVERY = "DELHIVERY";
    private static final Set<String> BOOKABLE = Set.of("PAID", "PROCESSING", "READY");
    private static final Set<String> PIECE_UNITS = Set.of("pieces", "piece", "pcs", "pc", "nos", "no", "set", "sets");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private DelhiveryClient delhivery;
    @Autowired private CourierRateService rates;
    @Autowired private AgentEventNotifier agentNotifier;

    /** 9 metres of fabric ≈ 1 kg. */
    @Value("${ecom.delivery.grams-per-metre:111}") private int gramsPerMetre;
    @Value("${delhivery.default-weight-grams:150}") private int gramsPerPiece;
    /** Courier charge when Delhivery is not set up or can't be reached (ordering never breaks). */
    @Value("${ecom.delivery.flat-charge:${boutique.delivery.flat-charge:150}}") private BigDecimal flatCharge;
    @Value("${boutique.delivery.transit-days:5}") private int transitDays;
    @Value("${delhivery.round-to:10}") private int roundTo;
    @Value("${delhivery.pickup-time:15:00:00}") private String pickupTime;
    @Value("${delhivery.pickup-cutoff-hour:13}") private int pickupCutoffHour;

    /** Thrown for a request staff / the customer can fix; status = HTTP status to answer with. */
    public static class EcomCourierException extends RuntimeException {
        public final int status;
        public EcomCourierException(int status, String message) { super(message); this.status = status; }
    }

    public record Quote(String pincode, boolean courierAvailable, BigDecimal courierCharge, boolean live,
                        int weightGrams, int transitDays, String message) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pincode", pincode);
            m.put("courierAvailable", courierAvailable);
            m.put("courierCharge", courierCharge);
            m.put("live", live);
            m.put("weightGrams", weightGrams);
            m.put("transitDays", transitDays);
            m.put("pickupAvailable", true);
            if (message != null) m.put("message", message);
            return m;
        }
    }

    public static boolean validPincode(String pincode) {
        return pincode != null && pincode.trim().matches("[1-9][0-9]{5}");
    }

    // ── Checkout ────────────────────────────────────────────────────────────

    /** Courier option for this customer's cart to the pincode. */
    public Quote quoteCart(String s, int customerId, String pincode) {
        List<Map<String, Object>> lines = jdbc.queryForList(
            "SELECT ci.product_id, ci.quantity, p.unit FROM \"" + s + "\".cart_items ci " +
            "JOIN \"" + s + "\".products p ON p.product_id = ci.product_id WHERE ci.customer_id = ?", customerId);
        if (lines.isEmpty()) throw new EcomCourierException(400, "Your cart is empty");
        return quote(s, lines, pincode);
    }

    /** lines: product_id, quantity, unit. */
    public Quote quote(String s, List<Map<String, Object>> lines, String pincode) {
        if (!validPincode(pincode)) throw new EcomCourierException(400, "Enter a valid 6-digit pincode");
        String pin = pincode.trim();
        int contents = contentsGrams(s, lines);
        CourierRateService.ParcelPlan plan = rates.plan(contents, null);

        if (!delhivery.enabled()) {
            return new Quote(pin, true, flatCharge.setScale(2, RoundingMode.HALF_UP), false, plan.parcelGrams(), transitDays, null);
        }
        Optional<Boolean> serviceable = delhivery.serviceable(pin);
        if (serviceable.isPresent() && !serviceable.get()) {
            return new Quote(pin, false, null, true, plan.parcelGrams(), transitDays,
                "Delhivery does not deliver to " + pin + " yet. You can pick up your order from the shop.");
        }
        Optional<BigDecimal> cost = delhivery.shippingCost(pin, plan.chargeableGrams());
        BigDecimal charge = cost.map(this::roundUp).orElse(flatCharge.setScale(2, RoundingMode.HALF_UP));
        log.info("ECOM_COURIER_QUOTE schema={} pin={} contents={}g parcel={}g chargeable={}g cost={} charge={}",
            s, pin, contents, plan.parcelGrams(), plan.chargeableGrams(), cost.orElse(null), charge);
        return new Quote(pin, true, charge, cost.isPresent(), plan.parcelGrams(), transitDays, null);
    }

    private BigDecimal roundUp(BigDecimal cost) {
        BigDecimal step = BigDecimal.valueOf(Math.max(roundTo, 1));
        return cost.divide(step, 0, RoundingMode.CEILING).multiply(step).setScale(2, RoundingMode.HALF_UP);
    }

    /** Fabric: ship_weight_grams per metre or 111 g; pieces: ship_weight_grams per piece or the default. */
    int contentsGrams(String s, List<Map<String, Object>> lines) {
        Set<Integer> ids = lines.stream().map(l -> ((Number) l.get("product_id")).intValue()).collect(Collectors.toSet());
        Map<Integer, Integer> weights = new HashMap<>();
        if (!ids.isEmpty() && hasColumn(s, "products", "ship_weight_grams")) {
            String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
            for (Map<String, Object> r : jdbc.queryForList("SELECT product_id, ship_weight_grams FROM \"" + s +
                    "\".products WHERE product_id IN (" + ph + ")", ids.toArray())) {
                Object w = r.get("ship_weight_grams");
                if (w != null && ((Number) w).intValue() > 0) weights.put(((Number) r.get("product_id")).intValue(), ((Number) w).intValue());
            }
        }
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> l : lines) {
            int pid = ((Number) l.get("product_id")).intValue();
            BigDecimal qty = new BigDecimal(String.valueOf(l.get("quantity")));
            boolean pieces = PIECE_UNITS.contains(String.valueOf(l.get("unit")).trim().toLowerCase(Locale.ROOT));
            int perUnit = weights.getOrDefault(pid, pieces ? gramsPerPiece : gramsPerMetre);
            total = total.add(BigDecimal.valueOf(perUnit).multiply(qty));
        }
        return Math.max(1, total.setScale(0, RoundingMode.CEILING).intValue());
    }

    // ── Staff ───────────────────────────────────────────────────────────────

    /** What would be booked (weight, cover, Delhivery's cost). Nothing is saved. */
    public Map<String, Object> plan(String s, int orderId, Integer weightOverride, String coverName) {
        Map<String, Object> order = order(s, orderId);
        int contents = weightOverride != null && weightOverride > 0 ? weightOverride : contentsGrams(s, lines(s, orderId));
        CourierRateService.ParcelPlan p = rates.plan(contents, rates.cover(coverName).orElse(null));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", delhivery.enabled());
        m.put("contentsGrams", contents);
        m.put("cover", p.cover().name());
        m.put("covers", rates.covers().stream().map(CourierRateService.Cover::name).toList());
        m.put("parcelGrams", p.parcelGrams());
        m.put("chargeableGrams", p.chargeableGrams());
        m.put("estimatedCost", delhivery.shippingCost(str(order.get("delivery_pincode")), p.chargeableGrams()).orElse(null));
        m.put("chargedToCustomer", order.get("delivery_charge"));
        return m;
    }

    /** Books Delhivery for a paid courier order: AWB + pickup request, order SHIPPED, the customer is told. */
    public Map<String, Object> book(String s, int orderId, Integer weightOverride, String coverName, String staff) {
        Map<String, Object> o = order(s, orderId);
        if (!COURIER.equals(o.get("delivery_method"))) {
            throw new EcomCourierException(409, "This order is for pickup from the shop, not courier delivery");
        }
        if (o.get("awb") != null) {
            throw new EcomCourierException(409, "Courier already booked (AWB " + o.get("awb") + ")");
        }
        if (!BOOKABLE.contains(str(o.get("status")))) {
            throw new EcomCourierException(409, "Only paid orders can be shipped (this one is " + o.get("status") + ")");
        }
        if (!delhivery.enabled()) {
            throw new EcomCourierException(422, "Delhivery is not set up yet (API token, pickup location, origin pincode)");
        }
        List<Map<String, Object>> lines = lines(s, orderId);
        int contents = weightOverride != null && weightOverride > 0 ? weightOverride : contentsGrams(s, lines);
        CourierRateService.ParcelPlan p = rates.plan(contents, rates.cover(coverName).orElse(null));
        String ref = reference(s, orderId);
        String desc = lines.stream().map(l -> str(l.get("product_name"))).filter(Objects::nonNull).collect(Collectors.joining(", "));
        LocalDate orderDate = o.get("created_at") instanceof Timestamp t ? t.toLocalDateTime().toLocalDate() : LocalDate.now(IST);
        String awb;
        try {
            awb = delhivery.createShipment(new DelhiveryClient.Shipment(ref, str(o.get("delivery_name")),
                str(o.get("delivery_address")), str(o.get("delivery_pincode")), str(o.get("delivery_city")), "",
                phone10(str(o.get("delivery_phone"))), trim(desc, 100), (BigDecimal) o.get("amount"),
                Math.max(1, lines.size()), p.parcel(), orderDate));
        } catch (CourierException e) {
            throw new EcomCourierException(422, e.getMessage());
        }
        String pickupId = delhivery.requestPickup(pickupDate(), pickupTime, 1).orElse(null);
        BigDecimal cost = delhivery.shippingCost(str(o.get("delivery_pincode")), p.chargeableGrams()).orElse(null);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE \"" + s + "\".ecom_orders SET courier = ?, awb = ?, ship_weight_grams = ?, courier_cost = ?, " +
            "courier_pickup_id = ?, courier_status = 'Manifested', courier_location = NULL, courier_status_at = ?, " +
            "shipped_at = ?, courier_notified = 'dispatched', status = 'SHIPPED' WHERE order_id = ?",
            DELHIVERY, awb, p.parcelGrams(), cost, pickupId, Timestamp.valueOf(now), Timestamp.valueOf(now), orderId);
        log.info("ECOM_COURIER_BOOKED schema={} order={} ref={} awb={} parcel={}g cover={} by={}",
            s, orderId, ref, awb, p.parcelGrams(), p.cover().name(), staff);
        notifyCustomer(s, orderId, "order.dispatched", null);
        return courierInfo(order(s, orderId));
    }

    public String label(String s, int orderId) {
        Map<String, Object> o = order(s, orderId);
        if (o.get("awb") == null) throw new EcomCourierException(409, "Courier not booked yet");
        return delhivery.labelUrl(str(o.get("awb")))
            .orElseThrow(() -> new EcomCourierException(422, "Delhivery has no label for " + o.get("awb") + " yet - try again in a minute"));
    }

    /** Cancels the shipment before pickup; the order goes back to READY. */
    public Map<String, Object> cancel(String s, int orderId, String staff) {
        Map<String, Object> o = order(s, orderId);
        if (o.get("awb") == null || !DELHIVERY.equals(o.get("courier"))) throw new EcomCourierException(409, "No Delhivery shipment to cancel");
        if (!"SHIPPED".equals(o.get("status"))) throw new EcomCourierException(409, "Only a shipment that is not delivered can be cancelled");
        try {
            delhivery.cancel(str(o.get("awb")));
        } catch (CourierException e) {
            throw new EcomCourierException(422, e.getMessage());
        }
        jdbc.update("UPDATE \"" + s + "\".ecom_orders SET courier = NULL, awb = NULL, courier_pickup_id = NULL, " +
            "courier_status = NULL, courier_location = NULL, courier_status_at = NULL, expected_delivery = NULL, " +
            "courier_cost = NULL, courier_notified = NULL, shipped_at = NULL, status = 'READY' WHERE order_id = ?", orderId);
        log.info("ECOM_COURIER_CANCELLED schema={} order={} awb={} by={}", s, orderId, o.get("awb"), staff);
        return courierInfo(order(s, orderId));
    }

    // ── Tracking ────────────────────────────────────────────────────────────

    /** One pass over this firm's shipped website parcels. */
    public Map<String, Integer> sync(String s) {
        Map<String, Integer> stats = new LinkedHashMap<>(Map.of("checked", 0, "updated", 0, "out_for_delivery", 0, "delivered", 0));
        if (!delhivery.enabled() || !hasColumn(s, "ecom_orders", "awb")) return stats;
        List<Map<String, Object>> shipped = jdbc.queryForList(
            "SELECT order_id, awb, courier_status, courier_location, courier_notified FROM \"" + s + "\".ecom_orders " +
            "WHERE status = 'SHIPPED' AND courier = ? AND awb IS NOT NULL ORDER BY shipped_at", DELHIVERY);
        for (Map<String, Object> o : shipped) {
            int id = ((Number) o.get("order_id")).intValue();
            Optional<DelhiveryClient.Tracking> t = delhivery.track(str(o.get("awb")));
            stats.merge("checked", 1, Integer::sum);
            if (t.isEmpty()) continue;
            DelhiveryClient.Tracking tr = t.get();
            if (!Objects.equals(tr.status(), o.get("courier_status")) || !Objects.equals(tr.location(), o.get("courier_location"))) {
                jdbc.update("UPDATE \"" + s + "\".ecom_orders SET courier_status = ?, courier_location = ?, " +
                    "courier_status_at = NOW(), expected_delivery = COALESCE(?, expected_delivery) WHERE order_id = ?",
                    trim(tr.status(), 60), trim(tr.location(), 150), trim(tr.expectedDelivery(), 40), id);
                stats.merge("updated", 1, Integer::sum);
            }
            String notified = str(o.get("courier_notified"));
            if (tr.delivered()) {
                jdbc.update("UPDATE \"" + s + "\".ecom_orders SET status = 'DELIVERED', delivered_at = NOW(), " +
                    "courier_notified = 'delivered' WHERE order_id = ?", id);
                if (!"delivered".equals(notified)) notifyCustomer(s, id, "order.delivered", null);
                stats.merge("delivered", 1, Integer::sum);
                log.info("ECOM_COURIER_DELIVERED schema={} order={} awb={}", s, id, o.get("awb"));
            } else if (tr.outForDelivery() && !"out_for_delivery".equals(notified)) {
                jdbc.update("UPDATE \"" + s + "\".ecom_orders SET courier_notified = 'out_for_delivery' WHERE order_id = ?", id);
                notifyCustomer(s, id, "order.out_for_delivery", tr.location());
                stats.merge("out_for_delivery", 1, Integer::sum);
            }
        }
        return stats;
    }

    /** Courier fields for the customer's / staff's order view. */
    public static Map<String, Object> courierInfo(Map<String, Object> o) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("order_id", "status", "delivery_method", "items_total", "delivery_charge", "courier", "awb",
                "courier_status", "courier_location", "courier_status_at", "expected_delivery", "shipped_at", "delivered_at")) {
            m.put(k, o.get(k));
        }
        m.put("tracking_url", DELHIVERY.equals(o.get("courier")) ? DelhiveryClient.trackingUrl(str(o.get("awb"))) : null);
        return m;
    }

    /** Adds tracking_url to an order row (customer and staff lists). */
    public static void addTrackingUrl(Map<String, Object> o) {
        o.put("tracking_url", DELHIVERY.equals(o.get("courier")) ? DelhiveryClient.trackingUrl(str(o.get("awb"))) : null);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    /** Delhivery order reference, unique across firms sharing one Delhivery account: WEB-SRISA-123. */
    static String reference(String s, int orderId) {
        return "WEB-" + s.replaceFirst("^firm_", "").toUpperCase(Locale.ROOT) + "-" + orderId;
    }

    private void notifyCustomer(String s, int orderId, String event, String location) {
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> o = order(s, orderId);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("event", event);
                body.put("order_no", "#" + orderId);
                body.put("customer_phone", o.get("delivery_phone"));
                body.put("customer_name", o.get("delivery_name"));
                body.put("order_type", "WEBSITE");
                body.put("courier", o.get("courier"));
                body.put("awb", o.get("awb"));
                body.put("tracking_url", DelhiveryClient.trackingUrl(str(o.get("awb"))));
                if (location != null) body.put("courier_location", location);
                body.put("event_id", event + ":web:" + s + ":" + orderId + ":" + o.get("awb"));
                body.put("tenant", s);
                if (!agentNotifier.post(body, event + " website #" + orderId)) {
                    log.warn("ECOM_COURIER_NOTIFY_FAILED schema={} order={} event={}", s, orderId, event);
                }
            } catch (Exception e) {
                log.warn("ECOM_COURIER_NOTIFY_FAILED schema={} order={} event={}: {}", s, orderId, event, e.toString());
            }
        });
    }

    private Map<String, Object> order(String s, int orderId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM \"" + s + "\".ecom_orders WHERE order_id = ?", orderId);
        if (rows.isEmpty()) throw new EcomCourierException(404, "No order #" + orderId);
        return rows.get(0);
    }

    private List<Map<String, Object>> lines(String s, int orderId) {
        return jdbc.queryForList("SELECT product_id, product_name, quantity, unit FROM \"" + s +
            "\".ecom_order_items WHERE order_id = ? ORDER BY id", orderId);
    }

    private boolean hasColumn(String s, String table, String column) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = ? AND table_name = ? AND column_name = ?)",
            Boolean.class, s, table, column));
    }

    private LocalDate pickupDate() {
        ZonedDateTime now = ZonedDateTime.now(IST);
        LocalDate d = now.getHour() < pickupCutoffHour ? now.toLocalDate() : now.toLocalDate().plusDays(1);
        return d.getDayOfWeek() == DayOfWeek.SUNDAY ? d.plusDays(1) : d;
    }

    private static String phone10(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        return digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    private static String trim(String v, int max) { return v == null ? null : v.length() > max ? v.substring(0, max) : v; }
}
