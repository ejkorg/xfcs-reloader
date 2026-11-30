package com.onsemi.cim.apps.exensio.xfcsreloader.web;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.ExnrTokenDetails;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Read-only identity projection from the validated EXNR token. */
@RestController
@RequestMapping("/api/identity")
public class IdentityController {
    @GetMapping("/me")
    public ResponseEntity<?> me(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        ExnrTokenDetails details = authentication.getDetails() instanceof ExnrTokenDetails d
                ? d : new ExnrTokenDetails(List.of(), List.of());
        return ResponseEntity.ok(Map.of(
                "username", authentication.getName(),
                "roles", details.roles(),
                "sites", details.sites()));
    }
}
