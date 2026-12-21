package com.example.mybill.controller;

import com.example.mybill.dto.Firm;
import com.example.mybill.repository.FirmRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Website (mybill-ecom) view of Boutique → Collections: a collection is the "product" (e.g. Narayanpet Small Border,
 * one cover photo) and its items are the existing Products rows (each colour, with its own photos, price and stock).
 * Read-only: the cart, orders and billing keep working on the items' product ids.
 * Only ACTIVE FABRIC / READYMADE collections; dropship and wholesale collections are never shown here.
 */
@RestController
@RequestMapping("/api/public")
public class PublicCollectionController {

    private final FirmRepository firmRepository;
    private final JdbcTemplate jdbc;

    public PublicCollectionController(FirmRepository firmRepository, JdbcTemplate jdbc) {
        this.firmRepository = firmRepository;
        this.jdbc = jdbc;
    }

    /** All collections that have at least one item on the website, with their items. */
    @GetMapping("/{firmCode}/collections")
    public ResponseEntity<?> list(@PathVariable String firmCode) {
        Optional<Firm> firm = activeFirm(firmCode);
        if (firm.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(load(firm.get().getSchemaName(), null));
    }

    /** One collection by code (for ?collection=NSB links). */
    @GetMapping("/{firmCode}/collections/{code}")
    public ResponseEntity<?> get(@PathVariable String firmCode, @PathVariable String code) {
        Optional<Firm> firm = activeFirm(firmCode);
        if (firm.isEmpty()) return ResponseEntity.notFound().build();
        List<Map<String, Object>> found = load(firm.get().getSchemaName(), code.trim());
        return found.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(found.get(0));
    }

    private Optional<Firm> activeFirm(String firmCode) {
        return firmRepository.findByFirmCode(firmCode.toLowerCase().trim())
            .filter(f -> Boolean.TRUE.equals(f.getIsActive()));
    }

    // ── Loading ─────────────────────────────────────────────────────────────

    private List<Map<String, Object>> load(String s, String onlyCode) {
        if (!tableExists(s, "boutique_collections") || !tableExists(s, "boutique_collection_items")) return List.of();

        boolean hasStatus     = columnExists(s, "boutique_collections", "status");
        boolean hasItemStatus = columnExists(s, "boutique_collection_items", "status");
        boolean hasIsOnline   = columnExists(s, "products", "is_online");
        boolean hasSizes      = columnExists(s, "products", "sizes");
        boolean hasSubCatCol  = columnExists(s, "products", "sub_category_id");
        boolean hasSubCatTbl  = tableExists(s, "product_sub_category");
        boolean hasSubCatMap  = tableExists(s, "product_sub_cat_map");
        String q = "\"" + s + "\".";

        StringBuilder sql = new StringBuilder(
            "SELECT c.collection_id, c.code, c.name, c.description AS c_description, c.collection_type, " +
            "       c.cover_image_url, c.created_at AS c_created_at, " +
            "       i.item_code, i.colour, i.image_url AS item_image, i.sort_order, i.item_id, " +
            (hasItemStatus ? "i.status AS item_status, " : "NULL AS item_status, ") +
            "       p.product_id, p.product_name, p.description, p.category, p.unit, p.selling_price, " +
            "       p.stock_quantity, p.suitable_for, p.tags, p.created_at" +
            (hasSizes ? ", p.sizes" : ", NULL AS sizes") +
            (hasSubCatCol && hasSubCatTbl ? ", psc_d.sub_cat_name AS direct_sub_cat " : ", NULL AS direct_sub_cat ") +
            "FROM " + q + "boutique_collections c " +
            "JOIN " + q + "boutique_collection_items i ON i.collection_id = c.collection_id " +
            "JOIN " + q + "products p ON p.product_id = i.product_id " +
            "LEFT JOIN " + q + "product_category pc ON pc.category_name = p.category " +
            (hasSubCatCol && hasSubCatTbl
                ? "LEFT JOIN " + q + "product_sub_category psc_d ON psc_d.id = p.sub_category_id " : "") +
            "WHERE c.collection_type IN ('FABRIC', 'READYMADE') " +
            (hasStatus ? "AND c.status = 'ACTIVE' " : "AND c.is_active = TRUE ") +
            "AND p.is_active = TRUE " +
            (hasIsOnline ? "AND p.is_online = TRUE " : "") +
            "AND (pc.is_online = TRUE OR p.category IS NULL) " +
            "AND (i.image_url IS NOT NULL OR EXISTS (SELECT 1 FROM " + q + "product_images pi2 " +
            "     WHERE pi2.product_id = p.product_id AND (pi2.media_type IS NULL OR pi2.media_type = 'image'))) ");
        if (hasSubCatMap && hasSubCatTbl) {
            // Same rule as /products: a product mapped only to offline sub-categories is hidden.
            sql.append("AND (NOT EXISTS (SELECT 1 FROM ").append(q).append("product_sub_cat_map m WHERE m.product_id = p.product_id) ")
               .append("  OR EXISTS (SELECT 1 FROM ").append(q).append("product_sub_cat_map m JOIN ").append(q)
               .append("product_sub_category psc ON psc.id = m.sub_category_id ")
               .append("  WHERE m.product_id = p.product_id AND psc.is_online = TRUE)) ");
        }
        List<Object> params = new ArrayList<>();
        if (onlyCode != null) {
            sql.append("AND UPPER(c.code) = UPPER(?) ");
            params.add(onlyCode);
        }
        sql.append("ORDER BY c.created_at DESC NULLS LAST, c.collection_id, i.sort_order, i.item_id");

        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        if (rows.isEmpty()) return List.of();

        Set<Integer> productIds = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) productIds.add(num(r.get("product_id")).intValue());
        Map<Integer, List<String>> images = images(s, productIds);
        Map<Integer, Set<String>> subCats = subCategories(s, productIds, hasSubCatMap && hasSubCatTbl);

        Map<Integer, Map<String, Object>> collections = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            int cid = num(r.get("collection_id")).intValue();
            Map<String, Object> c = collections.computeIfAbsent(cid, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("code", r.get("code"));
                m.put("name", r.get("name"));
                m.put("description", r.get("c_description"));
                m.put("type", r.get("collection_type"));
                m.put("coverImage", r.get("cover_image_url"));
                m.put("createdAt", r.get("c_created_at"));
                m.put("items", new ArrayList<Map<String, Object>>());
                return m;
            });

            int pid = num(r.get("product_id")).intValue();
            Map<String, Object> product = new LinkedHashMap<>();
            product.put("productId", pid);
            product.put("productName", r.get("product_name"));
            product.put("description", r.get("description"));
            product.put("category", r.get("category"));
            product.put("unit", r.get("unit"));
            product.put("sellingPrice", r.get("selling_price"));
            product.put("stockQuantity", r.get("stock_quantity"));
            product.put("suitableFor", r.get("suitable_for"));
            product.put("tags", r.get("tags"));
            product.put("sizes", r.get("sizes"));
            product.put("createdAt", r.get("created_at"));
            List<String> imgs = new ArrayList<>(images.getOrDefault(pid, List.of()));
            String itemImage = (String) r.get("item_image");
            if (imgs.isEmpty() && itemImage != null && !itemImage.isBlank()) imgs.add(itemImage);
            product.put("images", imgs);
            Set<String> scs = new LinkedHashSet<>();
            String direct = (String) r.get("direct_sub_cat");
            if (direct != null && !direct.isBlank()) scs.add(direct);
            scs.addAll(subCats.getOrDefault(pid, Set.of()));
            product.put("subCategories", new ArrayList<>(scs));

            boolean soldOut = "SOLD_OUT".equals(r.get("item_status"))
                || num(r.get("stock_quantity")).compareTo(BigDecimal.ZERO) <= 0;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("itemCode", r.get("item_code"));
            item.put("colour", r.get("colour"));
            item.put("available", !soldOut);
            item.put("product", product);
            //noinspection unchecked
            ((List<Map<String, Object>>) c.get("items")).add(item);
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> c : collections.values()) {
            //noinspection unchecked
            List<Map<String, Object>> items = (List<Map<String, Object>>) c.get("items");
            List<Map<String, Object>> available = items.stream()
                .filter(i -> Boolean.TRUE.equals(i.get("available"))).collect(Collectors.toList());
            if (available.isEmpty()) continue;   // nothing to buy: hide it, like an out-of-stock product
            summarise(c, items, available);
            result.add(c);
        }
        return result;
    }

    /** Category, sub-categories, unit, price range, counts and cover photo from the items. */
    @SuppressWarnings("unchecked")
    private void summarise(Map<String, Object> c, List<Map<String, Object>> items, List<Map<String, Object>> available) {
        Map<String, Integer> catCount = new HashMap<>();
        Set<String> subCats = new TreeSet<>();
        BigDecimal min = null, max = null;
        String unit = null;
        for (Map<String, Object> it : items) {
            Map<String, Object> p = (Map<String, Object>) it.get("product");
            if (p.get("category") != null) catCount.merge((String) p.get("category"), 1, Integer::sum);
            subCats.addAll((List<String>) p.get("subCategories"));
            if (unit == null) unit = (String) p.get("unit");
        }
        for (Map<String, Object> it : available) {
            BigDecimal price = num(((Map<String, Object>) it.get("product")).get("sellingPrice"));
            if (min == null || price.compareTo(min) < 0) min = price;
            if (max == null || price.compareTo(max) > 0) max = price;
        }
        String category = catCount.entrySet().stream()
            .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);

        c.put("category", category);
        c.put("subCategories", new ArrayList<>(subCats));
        c.put("unit", unit);
        c.put("minPrice", min);
        c.put("maxPrice", max);
        c.put("itemCount", items.size());
        c.put("availableCount", available.size());
        String cover = (String) c.get("coverImage");
        if (cover == null || cover.isBlank()) {
            List<String> first = (List<String>) ((Map<String, Object>) available.get(0).get("product")).get("images");
            c.put("coverImage", first.isEmpty() ? null : first.get(0));
        }
        if (c.get("description") == null || ((String) c.get("description")).isBlank()) {
            c.put("description", ((Map<String, Object>) available.get(0).get("product")).get("description"));
        }
    }

    private Map<Integer, List<String>> images(String s, Set<Integer> ids) {
        Map<Integer, List<String>> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT product_id, image_url FROM \"" + s + "\".product_images " +
                "WHERE product_id IN (" + ph + ") AND (media_type IS NULL OR media_type = 'image') " +
                "ORDER BY product_id, image_id", ids.toArray())) {
            String url = (String) r.get("image_url");
            if (url != null && !url.isBlank()) {
                out.computeIfAbsent(num(r.get("product_id")).intValue(), k -> new ArrayList<>()).add(url);
            }
        }
        return out;
    }

    private Map<Integer, Set<String>> subCategories(String s, Set<Integer> ids, boolean enabled) {
        Map<Integer, Set<String>> out = new HashMap<>();
        if (!enabled || ids.isEmpty()) return out;
        String ph = ids.stream().map(i -> "?").collect(Collectors.joining(","));
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT m.product_id, psc.sub_cat_name FROM \"" + s + "\".product_sub_cat_map m " +
                "JOIN \"" + s + "\".product_sub_category psc ON psc.id = m.sub_category_id " +
                "WHERE psc.is_online = TRUE AND m.product_id IN (" + ph + ")", ids.toArray())) {
            String name = (String) r.get("sub_cat_name");
            if (name != null) out.computeIfAbsent(num(r.get("product_id")).intValue(), k -> new LinkedHashSet<>()).add(name);
        }
        return out;
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private static BigDecimal num(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal b) return b;
        return new BigDecimal(o.toString());
    }

    private boolean tableExists(String schema, String table) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = ?)",
            Boolean.class, schema, table));
    }

    private boolean columnExists(String schema, String table, String column) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM information_schema.columns " +
            "WHERE table_schema = ? AND table_name = ? AND column_name = ?)",
            Boolean.class, schema, table, column));
    }
}
