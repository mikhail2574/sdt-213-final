package dev.coreplatform;

import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Server-to-server staff list for Academic Scheduling (GET /integrations/staff with the Scheduling module key).
 * Scheduling assigns instructors and matches schedule imports against it before those people ever sign in there.
 *
 * <p>{@code role} uses Scheduling's own role names, with the same mapping Scheduling applies to introspection:
 * Faculty is INSTRUCTOR; Administrator and Staff (including Operator/Viewer console access) with
 * {@code scheduling.manage} are SCHEDULER. Students, Applicants and accounts without {@code modules.scheduling}
 * are not listed. {@code core_role} carries the effective Core role for reference.
 */
@Service
public class StaffDirectoryService {
    static final int LIMIT = 5000;
    private final PlatformRepository db;
    private final ModuleService modules;
    private final AccessService access;
    public StaffDirectoryService(PlatformRepository db, ModuleService modules, AccessService access) {
        this.db = db; this.modules = modules; this.access = access;
    }

    public List<Map<String, Object>> staff(String key) {
        if (!"scheduling".equals(modules.authenticate(key))) throw new ResponseStatusException(FORBIDDEN, "The staff directory is available to Academic Scheduling only");
        Map<String, Set<String>> permissions = new HashMap<>();
        for (var row : db.rows("SELECT role_code,permission FROM role_permissions"))
            permissions.computeIfAbsent(row.get("role_code").toString(), r -> new HashSet<>()).add(row.get("permission").toString());
        var result = new ArrayList<Map<String, Object>>();
        for (var u : db.rows("SELECT id,name,email,role,console_access,department FROM users WHERE status='Active' AND role IN ('Administrator','Staff','Faculty') ORDER BY id LIMIT " + LIMIT)) {
            String coreRole = access.role(u);
            var granted = permissions.getOrDefault(coreRole, Set.of());
            String role = schedulingRole(coreRole, granted);
            if (role == null) continue;
            String department = Objects.toString(u.get("department"), "").strip();
            var member = new LinkedHashMap<String, Object>();
            member.put("id", u.get("id").toString());
            member.put("name", u.get("name"));
            member.put("email", u.get("email"));
            member.put("role", role);
            member.put("department", department);
            member.put("departments", "SCHEDULER".equals(role) && !department.isEmpty() ? List.of(department) : List.of());
            member.put("core_role", coreRole);
            result.add(member);
        }
        return result;
    }

    /** Mirrors Scheduling's CoreJwtDecoder, so the directory and signed-in sessions agree on every person's role. */
    static String schedulingRole(String coreRole, Set<String> permissions) {
        if (!permissions.contains("modules.scheduling")) return null;
        return switch (coreRole) {
            case "Faculty" -> "INSTRUCTOR";
            case "Administrator", "Staff", "Operator", "Viewer" -> permissions.contains("scheduling.manage") ? "SCHEDULER" : null;
            default -> null;
        };
    }
}
