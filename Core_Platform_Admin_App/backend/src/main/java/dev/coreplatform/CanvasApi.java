package dev.coreplatform;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/** Canvas LMS integration: administrator controls and the portal's upcoming-work feed. */
@RestController
@RequestMapping("/api/v1")
public class CanvasApi {
    private final CanvasService canvas;
    public CanvasApi(CanvasService canvas) { this.canvas = canvas; }

    @GetMapping("/integrations/canvas") public Map<String, Object> status(@AuthenticationPrincipal Jwt jwt) { return canvas.status(jwt); }

    @PostMapping("/integrations/canvas/sync") public Map<String, Object> sync(@AuthenticationPrincipal Jwt jwt) { return canvas.sync(jwt); }

    public record Timetable(@NotBlank @Size(max = 100) String term) {}

    /** Publishes a published Academic Scheduling term to the Canvas course calendars, as the signed-in administrator. */
    @PostMapping("/integrations/canvas/timetable") public Map<String, Object> timetable(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Authorization") String bearer, @Valid @RequestBody Timetable body) {
        return canvas.publishTimetable(jwt, bearer, body.term());
    }

    @GetMapping("/me/canvas/upcoming") public Map<String, Object> upcoming(@AuthenticationPrincipal Jwt jwt) { return canvas.upcoming(jwt); }
}
