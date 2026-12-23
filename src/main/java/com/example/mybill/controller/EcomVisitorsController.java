package com.example.mybill.controller;

import com.example.mybill.multitenancy.JwtUtil;
import com.example.mybill.multitenancy.TenantContext;
import com.example.mybill.service.EcomVisitorsService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Website visitors report for mybill-ui (admins only): GET /api/ecom-visitors?days=30 | ?month=2026-12 [&refresh=true]. */
@RestController
@RequestMapping("/api/ecom-visitors")
public class EcomVisitorsController {

    @Autowired private EcomVisitorsService visitors;
    @Autowired private JwtUtil jwtUtil;

    @GetMapping
    public ResponseEntity<?> report(@RequestParam(required = false) Integer days,
                                    @RequestParam(required = false) String month,
                                    @RequestParam(defaultValue = "false") boolean refresh,
                                    HttpServletRequest request) {
        String schema = TenantContext.getCurrentTenant();
        if (schema == null || "public".equals(schema)) return ResponseEntity.status(401).body(Map.of("error", "Open a firm first"));
        String role;
        try {
            Claims c = jwtUtil.extractClaims(request.getHeader("Authorization").substring("Bearer ".length()));
            role = c.get("role", String.class);
        } catch (Exception e) {
            return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
        }
        if (!"ADMIN".equals(role) && !"SUPERADMIN".equals(role)) {
            return ResponseEntity.status(403).body(Map.of("error", "Only admins can see the website visitors"));
        }
        try {
            return ResponseEntity.ok(visitors.report(schema, days, month, refresh));
        } catch (EcomVisitorsService.VisitorsException e) {
            return ResponseEntity.status(e.status).body(Map.of("error", e.getMessage()));
        }
    }
}
