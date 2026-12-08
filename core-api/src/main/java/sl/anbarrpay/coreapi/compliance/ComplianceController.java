package sl.anbarrpay.coreapi.compliance;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sl.anbarrpay.coreapi.auth.AuthSessionStore;

/**
 * Customer KYC endpoints and the staff surfaces for KYC review, audit trail and roles.
 *
 * <pre>
 * POST /v1/kyc/submissions                  customer   submit NIN, ID and document keys
 * GET  /v1/kyc/status                       customer   own status, tier and limits
 * GET  /v1/admin/kyc/pending                compliance, admin
 * POST /v1/admin/kyc/{userId}/approve       compliance, admin   {tier}
 * POST /v1/admin/kyc/{userId}/reject        compliance, admin   {reason}
 * GET  /v1/admin/audit-events               admin, compliance, ops
 * POST /v1/admin/users/{userId}/roles       admin      {role}
 * POST /v1/admin/users/{userId}/roles/revoke admin     {role}
 * </pre>
 */
@RestController
@RequestMapping("/v1")
public class ComplianceController {

    private final AuthSessionStore sessions;
    private final Roles roles;
    private final KycService kyc;
    private final AuditLog audit;

    public ComplianceController(AuthSessionStore sessions, Roles roles, KycService kyc, AuditLog audit) {
        this.sessions = sessions;
        this.roles = roles;
        this.kyc = kyc;
        this.audit = audit;
    }

    public record DocumentRef(@NotBlank String document_type, @NotBlank String file_key) {}

    public record KycSubmission(@NotBlank String nin, @NotBlank String id_type, @NotBlank String id_number,
                                List<DocumentRef> documents) {}

    public record ApproveRequest(int tier) {}

    public record RejectRequest(@NotBlank String reason) {}

    public record RoleRequest(@NotBlank String role) {}

    @PostMapping("/kyc/submissions")
    public ResponseEntity<Map<String, Object>> submit(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @Valid @RequestBody KycSubmission request
    ) {
        String userId = sessions.requireUserId(authorization);
        List<KycService.SubmittedDocument> docs = request.documents() == null ? List.of()
            : request.documents().stream()
                .map(d -> new KycService.SubmittedDocument(d.document_type(), d.file_key())).toList();
        return ResponseEntity.accepted().body(
            kyc.submit(userId, request.nin(), request.id_type(), request.id_number(), docs));
    }

    @GetMapping("/kyc/status")
    public Map<String, Object> status(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return kyc.status(sessions.requireUserId(authorization));
    }

    @GetMapping("/admin/kyc/pending")
    public Map<String, Object> pending(@RequestHeader(value = "Authorization", required = false) String authorization) {
        roles.require(authorization, "compliance", "admin");
        return Map.of("data", kyc.pending());
    }

    @PostMapping("/admin/kyc/{userId}/approve")
    public Map<String, Object> approve(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String userId,
        @RequestBody ApproveRequest request
    ) {
        String reviewer = roles.require(authorization, "compliance", "admin");
        return kyc.approve(reviewer, userId, request.tier() == 0 ? 1 : request.tier());
    }

    @PostMapping("/admin/kyc/{userId}/reject")
    public Map<String, Object> reject(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String userId,
        @Valid @RequestBody RejectRequest request
    ) {
        String reviewer = roles.require(authorization, "compliance", "admin");
        return kyc.reject(reviewer, userId, request.reason());
    }

    @GetMapping("/admin/audit-events")
    public Map<String, Object> auditEvents(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @RequestParam(required = false) String action,
        @RequestParam(required = false) String resource_id,
        @RequestParam(defaultValue = "100") int limit
    ) {
        String viewer = roles.require(authorization, "admin", "compliance", "ops");
        audit.record(viewer, "audit.viewed", "audit_events", null, null);
        return Map.of("data", audit.recent(action, resource_id, limit));
    }

    @PostMapping("/admin/users/{userId}/roles")
    public Map<String, Object> grant(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String userId,
        @Valid @RequestBody RoleRequest request
    ) {
        String admin = roles.require(authorization, "admin");
        roles.grant(admin, userId, request.role());
        return Map.of("user_id", userId, "roles", roles.rolesOf(userId));
    }

    @PostMapping("/admin/users/{userId}/roles/revoke")
    public Map<String, Object> revoke(
        @RequestHeader(value = "Authorization", required = false) String authorization,
        @PathVariable String userId,
        @Valid @RequestBody RoleRequest request
    ) {
        String admin = roles.require(authorization, "admin");
        roles.revoke(admin, userId, request.role());
        return Map.of("user_id", userId, "roles", roles.rolesOf(userId));
    }
}
